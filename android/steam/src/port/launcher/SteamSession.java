package port.launcher;

import in.dragonbra.javasteam.enums.ELicenseFlags;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.networking.steam3.ProtocolTypes;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.CAuthentication_AllowedConfirmation;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.QrAuthSession;
import in.dragonbra.javasteam.steam.authentication.SteamAuthentication;
import in.dragonbra.javasteam.steam.discovery.ServerQuality;
import in.dragonbra.javasteam.steam.handlers.steamapps.License;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.AccountInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.types.AsyncJobMultiple;
import in.dragonbra.javasteam.types.KeyValue;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/** A connection to Steam for one player: sign-in by QR code or by password, and log-on with the token it gives. Every
 *  call blocks, so it belongs on a worker thread; close() from another thread ends a call that waits. The token and the
 *  account name are for the caller to keep; the password is only sent to Steam, encrypted, and kept nowhere. None of them
 *  is ever logged or part of a message. */
final class SteamSession implements Closeable {
    /** Receives the link to show as a QR code, again each time Steam replaces it (about twice a minute); null while
     *  there is none, because the connection was lost and a new one is being made. */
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

    private static final int CONNECT_SECONDS = 6, ANSWER_SECONDS = 20, LOG_ON_ATTEMPTS = 5, SIGN_IN_ATTEMPTS = 3,
        CONNECT_ATTEMPTS = 8, QUICK_ATTEMPTS = 6;
    /** Tells this client apart from a Steam client on a PC behind the same address, which it would log off otherwise. */
    private static final int LOGIN_ID = 0x504C4E43;
    /** Held while a session is logged on: with one login id a second one of this launcher would end the first. */
    private static final ReentrantLock ONE = new ReentrantLock();

    interface Stopped { boolean stopped(); }

    /** Waits for the turn of a session, or until the caller is stopped (IOException). leave() ends the turn. */
    static void enter(Stopped caller) throws IOException, InterruptedException {
        while (!ONE.tryLock(200, TimeUnit.MILLISECONDS)) if (caller.stopped()) throw new IOException("stopped while another session was open");
    }

    static void leave() { ONE.unlock(); }

    private static final long PAUSE_MS = 2000L, NEXT_SERVER_MS = 200L, ENDED_MS = 1000L, REACH_MS = 45_000L, AWAY_MS = 120_000L;

    private static final long CLIENT_ID = new java.security.SecureRandom().nextLong() >>> 1;
    private final SteamClient client;
    private final Thread pump;
    private volatile CompletableFuture<Boolean> connected = new CompletableFuture<>();
    private volatile CompletableFuture<EResult> loggedOn = new CompletableFuture<>();
    private final CompletableFuture<List<License>> licences = new CompletableFuture<>();
    private final CompletableFuture<String> name = new CompletableFuture<>();
    private volatile Future<?> waiting;
    private volatile boolean closed;
    private volatile int region;
    private final LinkedBlockingQueue<String> guardCodes = new LinkedBlockingQueue<>();   /* entered by the player */

    SteamSession() { this(0); }

    /** With the region (Steam's "cell") that an earlier log-on was told, 0 when there is none: without it Steam guesses, and
     *  often names servers on another continent. */
    SteamSession(int region) {
        this.region = region;
        SteamCrypto.install();
        client = new SteamClient(SteamConfiguration.create(b -> b.withCellID(region)));
        final CallbackManager manager = new CallbackManager(client);
        manager.subscribe(ConnectedCallback.class, c -> connected.complete(true));
        manager.subscribe(DisconnectedCallback.class, c -> connected.complete(false));
        manager.subscribe(LoggedOnCallback.class, c -> {
            if (c.getResult() == EResult.OK && c.getCellID() > 0) this.region = c.getCellID();
            loggedOn.complete(c.getResult());
        });
        manager.subscribe(LicenseListCallback.class, c -> { if (c.getResult() == EResult.OK) licences.complete(c.getLicenseList()); });
        manager.subscribe(AccountInfoCallback.class, c -> name.complete(c.getPersonaName()));
        pump = new Thread(() -> { while (!closed) manager.runWaitCallbacks(500L); }, "steam-callbacks");
        pump.setDaemon(true);
        pump.start();
    }

    SteamClient client() { return client; }

    /** Waits until the player approves the code in the Steam app. Steam drops a connection that waits long, so a new
     *  one with a new code follows until the time is up (TimeoutException). IOException: Steam cannot be reached. */
    Login signIn(String deviceName, CodeListener codes, long timeoutMs) throws IOException, InterruptedException, TimeoutException {
        long deadline = now() + timeoutMs;
        int failures = 0;
        while (left(deadline) > 0) {
            if (!reach(deadline)) {
                if (left(deadline) <= 0) break;
                throw new IOException("Steam cannot be reached");
            }
            boolean shown = false;
            try {
                AuthSessionDetails details = new AuthSessionDetails();
                details.deviceFriendlyName = deviceName;
                details.persistentSession = true;
                QrAuthSession session = await(new SteamAuthentication(client).beginAuthSessionViaQR(details), ANSWER_SECONDS * 1000L);
                codes.onCode(session.getChallengeUrl());
                shown = true;
                failures = 0;
                session.setChallengeUrlChanged(s -> codes.onCode(s.getChallengeUrl()));
                AuthPollResult result = await(session.pollingWaitForResult(), Math.max(1L, left(deadline)));
                return new Login(result.getAccountName(), result.getRefreshToken());
            } catch (AuthenticationException | ExecutionException | CancellationException | TimeoutException dropped) {
                checkOpen();
                if (left(deadline) <= 0) break;
                client.disconnect();
                if (shown) codes.onCode(null);
                else ++failures;
            }
            if (failures >= SIGN_IN_ATTEMPTS) throw new IOException("Steam cannot be reached");
            pause(deadline);
        }
        throw new TimeoutException("no approval in the Steam app");
    }

    /** Signs in with the account's name and password; the listener is told what Steam wants from the player then.
     *  RefusedException: Steam does not take them. TimeoutException and IOException as for the QR code. */
    Login signIn(String deviceName, String account, String password, SteamPassword.Listener listener, long timeoutMs)
            throws IOException, InterruptedException, TimeoutException {
        long deadline = now() + timeoutMs;
        CredentialsAuthSession session = begin(deviceName, account, password, deadline);
        boolean nothing = false, approval = false, appCode = false, emailCode = false;
        for (CAuthentication_AllowedConfirmation one : session.getAllowedConfirmations()) {
            EAuthSessionGuardType type = one.getConfirmationType();
            nothing |= type == EAuthSessionGuardType.k_EAuthSessionGuardType_None;
            approval |= type == EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceConfirmation;
            appCode |= type == EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode;
            emailCode |= type == EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode;
        }
        SteamPassword.Steam steam = new SteamPassword.Steam() {
            @Override public Login poll() throws SteamPassword.AnswerException, IOException, InterruptedException {
                AuthPollResult result = ask(session::pollAuthSessionStatus);
                return result == null ? null : new Login(result.getAccountName(), result.getRefreshToken());
            }
            @Override public void send(String code, boolean email) throws SteamPassword.AnswerException, IOException, InterruptedException {
                ask(() -> session.sendSteamGuardCode(code, email ? EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode
                    : EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode));
            }
            @Override public boolean again() throws IOException, InterruptedException {
                client.disconnect();
                pause(deadline);
                return reach(deadline);
            }
        };
        return SteamPassword.wait(steam, new SteamPassword.Allowed(nothing, approval, appCode, emailCode), listener, guardCodes,
            Math.max(1000L, (long) (session.getPollingInterval() * 1000f)), left(deadline), AWAY_MS);
    }

    /** A Steam Guard code for the sign-in under way. Returns at once, on any thread. */
    void enterCode(String code) { guardCodes.offer(code); }

    private CredentialsAuthSession begin(String deviceName, String account, String password, long deadline)
            throws IOException, InterruptedException, TimeoutException {
        for (int attempt = 0; attempt < SIGN_IN_ATTEMPTS; ++attempt) {
            if (attempt > 0) { client.disconnect(); pause(deadline); }
            if (left(deadline) <= 0) throw new TimeoutException("Steam did not answer in time");
            if (!reach(deadline)) break;
            AuthSessionDetails details = new AuthSessionDetails();
            details.deviceFriendlyName = deviceName;
            details.persistentSession = true;
            details.username = account;
            details.password = password;
            try { return ask(() -> new SteamAuthentication(client).beginAuthSessionViaCredentials(details)); }
            catch (SteamPassword.AnswerException e) {
                SteamPassword.Refusal why = SteamPassword.refusal(e.result);
                if (why != null) throw new SteamPassword.RefusedException(why, e.result);
            }
        }
        throw new IOException("Steam cannot be reached");
    }

    private interface Question<T> { Future<T> ask() throws AuthenticationException; }

    /** An answer of the sign-in service, or Steam's result when it is not the one hoped for. */
    private <T> T ask(Question<T> question) throws SteamPassword.AnswerException, IOException, InterruptedException {
        try { return await(question.ask(), ANSWER_SECONDS * 1000L); }
        catch (AuthenticationException e) { throw new SteamPassword.AnswerException(e.getResult()); }
        catch (ExecutionException e) {
            checkOpen();
            Throwable cause = e.getCause();
            throw new SteamPassword.AnswerException(cause instanceof AuthenticationException ? ((AuthenticationException) cause).getResult() : null);
        } catch (CancellationException | TimeoutException lost) {
            checkOpen();
            throw new SteamPassword.AnswerException(null);
        }
    }

    /** Logs on with a sign-in's token. Steam may send the client to another server first (TryAnotherCM). */
    void logOn(Login login) throws IOException, InterruptedException {
        LogOnDetails details = new LogOnDetails();
        details.setUsername(login.account);
        details.setAccessToken(login.token);
        details.setShouldRememberPassword(true);
        details.setLoginID(LOGIN_ID);
        logOn(user -> user.logOn(details));
    }

    /** Without an account: for tests of the connection. */
    void logOnAnonymous() throws IOException, InterruptedException { logOn(SteamUser::logOnAnonymous); }

    private interface Request { void send(SteamUser user); }

    private void logOn(Request request) throws IOException, InterruptedException {
        EResult last = null;
        for (int attempt = 0; attempt < LOG_ON_ATTEMPTS; ++attempt) {
            if (attempt > 0) { client.disconnect(); pause(Long.MAX_VALUE); }
            if (!reach(Long.MAX_VALUE)) throw new IOException("Steam cannot be reached");
            loggedOn = new CompletableFuture<>();
            request.send(client.getHandler(SteamUser.class));
            try { last = await(loggedOn, ANSWER_SECONDS * 1000L); }
            catch (ExecutionException | CancellationException | TimeoutException silent) { checkOpen(); continue; }
            if (last == EResult.OK) return;
            if (last != EResult.TryAnotherCM && last != EResult.ServiceUnavailable) throw new RefusedException(last);
        }
        throw new IOException(last == null ? "Steam does not answer" : "Steam is busy: " + last);
    }

    /** The name the account shows to others, not the one it signs in with; empty when Steam does not send it. */
    String displayName() throws IOException, InterruptedException {
        try {
            String shown = await(name, 5000L);
            return shown == null ? "" : shown;
        } catch (ExecutionException | CancellationException | TimeoutException none) {
            checkOpen();
            return "";
        }
    }

    /** The logged-on account's number, to tell one account from another. */
    String accountId() { return Long.toString(client.getHandler(SteamUser.class).getSteamID().convertToUInt64()); }

    /** The region Steam gave this connection at log-on, for the next session. */
    int region() { return region; }

    /** Names this sign-in to the cloud service, which keeps apart what several clients of an account do. */
    long clientId() { return CLIENT_ID; }

    /** Waits for an answer of a service like any other wait of the session: closing it ends the wait. */
    <T> T answer(Future<T> future) throws IOException, InterruptedException {
        try { return await(future, ANSWER_SECONDS * 1000L); }
        catch (ExecutionException | CancellationException | TimeoutException failed) {
            checkOpen();
            throw new IOException("Steam does not answer");
        }
    }

    /** Whether a licence of the logged-on account covers the app. False only when Steam answered for every licence:
     *  anything less is an IOException. A borrowed licence (Family Sharing) does not count. Ask this before any cloud
     *  call: for an app the account does not own the cloud list is empty and not an error. */
    boolean owns(int app) throws IOException, InterruptedException {
        Boolean owns = licences(Collections.singleton(app)).get(app);
        if (owns == null) throw new IOException("Steam's licence answer is incomplete");
        return owns;
    }

    /** The same for several apps at once; one that is missing in the answer is not known. */
    Map<Integer, Boolean> licences(Collection<Integer> apps) throws IOException, InterruptedException {
        Map<Integer, Boolean> has = new HashMap<>();
        try {
            List<PICSRequest> packages = new ArrayList<>();
            for (License licence : await(licences, ANSWER_SECONDS * 1000L))
                if (valid(licence.getLicenseFlags())) packages.add(new PICSRequest(licence.getPackageID(), licence.getAccessToken()));
            if (packages.isEmpty()) {
                for (int app : apps) has.put(app, false);
                return has;
            }
            Set<Integer> open = new HashSet<>();
            for (PICSRequest asked : packages) open.add(asked.getId());
            AsyncJobMultiple.ResultSet<PICSProductInfoCallback> answer = await(
                client.getHandler(SteamApps.class).picsGetProductInfo(new ArrayList<PICSRequest>(), packages).toFuture(), 60000L);
            for (PICSProductInfoCallback part : answer.getResults()) {
                open.removeAll(part.getUnknownPackages());
                for (PICSProductInfo info : part.getPackages().values()) {
                    for (KeyValue id : info.getKeyValues().get("appids").getChildren()) if (apps.contains(id.asInteger())) has.put(id.asInteger(), true);
                    if (!info.isMissingToken()) open.remove(info.getId());
                }
            }
            if (open.isEmpty() && answer.getComplete() && !answer.getFailed()) for (int app : apps) has.putIfAbsent(app, false);
            return has;
        } catch (ExecutionException | CancellationException | TimeoutException failed) {
            checkOpen();
            throw new IOException("Steam did not send the licences");
        }
    }

    private static boolean valid(EnumSet<ELicenseFlags> flags) {
        for (ELicenseFlags no : new ELicenseFlags[] {ELicenseFlags.Expired, ELicenseFlags.CancelledByUser, ELicenseFlags.CancelledByAdmin,
            ELicenseFlags.CancelledByPartner, ELicenseFlags.CancelledByFriendlyFraudLock, ELicenseFlags.Borrowed})
            if (flags.contains(no)) return false;
        return true;
    }

    /** Connects to one of the servers Steam names. It sometimes names servers first that drop every other connection at
     *  once; the library remembers those, so the next one is tried without a wait: a player may be waiting to play. The last
     *  attempts wait longer, for a network that is only just coming back. */
    private boolean reach(long deadline) throws IOException, InterruptedException {
        long end = Math.min(deadline, now() + REACH_MS);
        for (int attempt = 0; attempt < CONNECT_ATTEMPTS && left(end) > 0; ++attempt) {
            if (attempt >= QUICK_ATTEMPTS) pause(end);
            else if (attempt > 0) Thread.sleep(NEXT_SERVER_MS);
            if (connect(end)) return true;
        }
        return false;
    }

    private boolean connect(long deadline) throws IOException, InterruptedException {
        checkOpen();
        if (client.isConnected()) return true;
        connected = new CompletableFuture<>();
        client.connect();
        try { return await(connected, Math.max(1L, Math.min(CONNECT_SECONDS * 1000L, left(deadline)))); }
        catch (ExecutionException | CancellationException | TimeoutException none) {
            checkOpen();
            /* The library passes over a server that drops the connection, but would try one that hangs again. */
            InetSocketAddress silent = client.getCurrentEndpoint();
            if (silent != null) client.getServers().tryMark(silent, EnumSet.allOf(ProtocolTypes.class), ServerQuality.BAD);
            client.disconnect();
            /* The end is reported later, and must not be taken for the end of the next connection. */
            try { await(connected, ENDED_MS); }
            catch (ExecutionException | CancellationException | TimeoutException unreported) { checkOpen(); }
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

    /** Ends the connection; the token stays valid for the next session. Uses the network: not for the UI thread. */
    @Override public void close() {
        closed = true;   /* no return when it was: a connection begun meanwhile has to end too */
        Future<?> future = waiting;
        if (future != null) future.cancel(true);
        guardCodes.offer("");   /* wakes a sign-in that waits for a code; its next request ends it */
        client.disconnect();
    }
}
