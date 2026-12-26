package port.launcher;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.authentication.QrAuthSession;
import in.dragonbra.javasteam.steam.authentication.SteamAuthentication;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import java.io.Closeable;
import java.io.IOException;
import java.security.Provider;
import java.security.Security;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** A connection to Steam for one player: sign-in by QR code and log-on with the token it gives. Every call blocks, so
 *  it belongs on a worker thread; close() from another thread ends a call that waits. There is no sign-in by password.
 *  The token and the account name are for the caller to keep: they are never logged and are in no message. */
final class SteamSession implements Closeable {
    /** Receives the link to show as a QR code, again each time Steam replaces it (about twice a minute). */
    interface CodeListener { void onCode(String link); }

    /** What a sign-in gives and a later log-on needs. */
    static final class Login {
        final String account, token;
        Login(String account, String token) { this.account = account; this.token = token; }
        @Override public String toString() { return "Login"; }
    }

    /** Steam refused the log-on: with an expired or revoked token the player has to sign in again. */
    static final class RefusedException extends IOException {
        final EResult result;
        RefusedException(EResult result) { super("Steam refused the log-on: " + result); this.result = result; }
        boolean signInAgain() {
            return result == EResult.InvalidPassword || result == EResult.AccessDenied || result == EResult.Expired
                || result == EResult.Revoked || result == EResult.InvalidSignature;
        }
    }

    private static final int CONNECT_SECONDS = 30, ANSWER_SECONDS = 20, LOG_ON_ATTEMPTS = 5;
    private static final long PAUSE_MS = 2000L;

    private final SteamClient client;
    private final Thread pump;
    private volatile CompletableFuture<Boolean> connected = new CompletableFuture<>();
    private volatile CompletableFuture<EResult> loggedOn = new CompletableFuture<>();
    private volatile Future<?> waiting;
    private volatile boolean closed;

    SteamSession() {
        installCrypto();
        client = new SteamClient();
        final CallbackManager manager = new CallbackManager(client);
        manager.subscribe(ConnectedCallback.class, c -> connected.complete(true));
        manager.subscribe(DisconnectedCallback.class, c -> connected.complete(false));
        manager.subscribe(LoggedOnCallback.class, c -> loggedOn.complete(c.getResult()));
        pump = new Thread(() -> { while (!closed) manager.runWaitCallbacks(500L); }, "steam-callbacks");
        pump.setDaemon(true);
        pump.start();
    }

    /** Android's own "BC" provider has had the algorithms Steam's protocol needs removed: the packaged one replaces it. */
    private static synchronized void installCrypto() {
        Provider present = Security.getProvider("BC");
        if (present instanceof BouncyCastleProvider) return;
        if (present != null) Security.removeProvider("BC");
        Security.addProvider(new BouncyCastleProvider());
    }

    SteamClient client() { return client; }

    /** Waits until the player approves the code in the Steam app. Steam drops a connection that waits long, so a new
     *  one with a new code follows until the time is up (TimeoutException). */
    Login signIn(String deviceName, CodeListener codes, long timeoutMs) throws IOException, InterruptedException, TimeoutException {
        long deadline = now() + timeoutMs;
        while (left(deadline) > 0) {
            if (connect(deadline)) {
                try {
                    AuthSessionDetails details = new AuthSessionDetails();
                    details.deviceFriendlyName = deviceName;
                    details.persistentSession = true;
                    QrAuthSession session = await(new SteamAuthentication(client).beginAuthSessionViaQR(details), ANSWER_SECONDS * 1000L);
                    codes.onCode(session.getChallengeUrl());
                    session.setChallengeUrlChanged(s -> codes.onCode(s.getChallengeUrl()));
                    AuthPollResult result = await(session.pollingWaitForResult(), Math.max(1L, left(deadline)));
                    return new Login(result.getAccountName(), result.getRefreshToken());
                } catch (AuthenticationException | ExecutionException | CancellationException | TimeoutException dropped) {
                    checkOpen();
                }
            }
            pause(deadline);
        }
        throw new TimeoutException("no approval in the Steam app");
    }

    /** Logs on with a sign-in's token. Steam may send the client to another server first (TryAnotherCM). */
    void logOn(Login login) throws IOException, InterruptedException {
        LogOnDetails details = new LogOnDetails();
        details.setUsername(login.account);
        details.setAccessToken(login.token);
        details.setShouldRememberPassword(true);
        logOn(user -> user.logOn(details));
    }

    /** Without an account: for tests of the connection. */
    void logOnAnonymous() throws IOException, InterruptedException { logOn(SteamUser::logOnAnonymous); }

    private interface Request { void send(SteamUser user); }

    private void logOn(Request request) throws IOException, InterruptedException {
        EResult last = null;
        for (int attempt = 0; attempt < LOG_ON_ATTEMPTS; ++attempt) {
            if (attempt > 0) { client.disconnect(); pause(Long.MAX_VALUE); }
            if (!connect(Long.MAX_VALUE)) continue;
            loggedOn = new CompletableFuture<>();
            request.send(client.getHandler(SteamUser.class));
            try { last = await(loggedOn, ANSWER_SECONDS * 1000L); }
            catch (ExecutionException | CancellationException | TimeoutException silent) { checkOpen(); continue; }
            if (last == EResult.OK) return;
            if (last != EResult.TryAnotherCM && last != EResult.ServiceUnavailable) throw new RefusedException(last);
        }
        throw new IOException(last == null ? "Steam does not answer" : "Steam is busy: " + last);
    }

    private boolean connect(long deadline) throws IOException, InterruptedException {
        checkOpen();
        if (client.isConnected()) return true;
        connected = new CompletableFuture<>();
        client.connect();
        try { return await(connected, Math.max(1L, Math.min(CONNECT_SECONDS * 1000L, left(deadline)))); }
        catch (ExecutionException | CancellationException | TimeoutException none) {
            checkOpen();
            client.disconnect();
            return false;
        }
    }

    private <T> T await(Future<T> future, long ms) throws IOException, InterruptedException, ExecutionException, TimeoutException {
        waiting = future;
        try {
            checkOpen();
            return future.get(ms, TimeUnit.MILLISECONDS);
        } finally { waiting = null; }
    }

    private void pause(long deadline) throws IOException, InterruptedException {
        Thread.sleep(Math.max(0L, Math.min(PAUSE_MS, left(deadline))));
        checkOpen();
    }

    private void checkOpen() throws IOException { if (closed) throw new IOException("the Steam session is closed"); }
    private static long now() { return System.nanoTime() / 1000000L; }
    private static long left(long deadline) { return deadline == Long.MAX_VALUE ? Long.MAX_VALUE : deadline - now(); }

    /** Ends the connection; the token stays valid for the next session. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        Future<?> future = waiting;
        if (future != null) future.cancel(true);
        client.disconnect();
    }
}
