package port.launcher;

import in.dragonbra.javasteam.enums.EResult;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** What follows once Steam has taken an account name and a password: the approval in the Steam app or a code, whichever
 *  the player gives first. The conversation itself is behind Steam, so that it can be tested without one. */
final class SteamPassword {
    enum Refusal { WRONG, TOO_MANY, UNSUPPORTED, OTHER }

    /** Steam did not take the name and the password, and asking again at once would not help. */
    static final class RefusedException extends IOException {
        final Refusal why;
        final EResult result;   /* Steam's own word, or null */
        RefusedException(Refusal why, EResult result) {
            super("Steam refused the sign-in: " + why + (result == null ? "" : " (" + result + ")"));
            this.why = why;
            this.result = result;
        }
    }

    /** Steam's answer to one request of the conversation. */
    static final class AnswerException extends Exception {
        final EResult result;   /* null: no answer, the connection was lost */
        AnswerException(EResult result) { super("Steam answered " + result); this.result = result; }
    }

    /** What the player has to do now; called on the session's thread. */
    interface Listener {
        /** Approve in the Steam app. code: a code from that app does as well. */
        void onApproval(boolean code);
        /** Enter a code: from an email or from the Steam app. wrong: the last one was not accepted. */
        void onCode(boolean email, boolean wrong);
    }

    interface Steam {
        /** The sign-in, or null while Steam waits for the player. */
        SteamSession.Login poll() throws AnswerException, IOException, InterruptedException;
        void send(String code, boolean email) throws AnswerException, IOException, InterruptedException;
        /** Connects again after a lost connection, with a pause before. False: no way to Steam at the moment. */
        boolean again() throws IOException, InterruptedException;
    }

    /** What Steam accepts for this sign-in. */
    static final class Allowed {
        final boolean nothing, approval, appCode, emailCode;
        Allowed(boolean nothing, boolean approval, boolean appCode, boolean emailCode) {
            this.nothing = nothing;
            this.approval = approval;
            this.appCode = appCode;
            this.emailCode = emailCode;
        }
    }

    private static final int LOST_IN_A_ROW = 3;

    private SteamPassword() { }

    /** Why Steam refused the name and the password; null when the same request may succeed on another try. */
    static Refusal refusal(EResult result) {
        if (temporary(result)) return null;
        switch (result) {
        case InvalidPassword: case AccountNotFound: case InvalidName: case IllegalPassword: return Refusal.WRONG;
        case RateLimitExceeded: case AccountLoginDeniedThrottle: return Refusal.TOO_MANY;
        default: return Refusal.OTHER;
        }
    }

    /** No answer, or one of a server that cannot serve now. */
    private static boolean temporary(EResult result) {
        if (result == null) return true;
        switch (result) {
        case NoConnection: case ConnectFailed: case RemoteDisconnect: case TryAnotherCM: case ServiceUnavailable: case Busy: case Timeout:
            return true;
        default: return false;
        }
    }

    /** The sign-in no longer exists: refused in the Steam app, or too old. */
    private static boolean over(EResult result) {
        return result == EResult.Expired || result == EResult.FileNotFound || result == EResult.AccessDenied;
    }

    /** Waits for the player. TimeoutException: too late, or refused in the Steam app. IOException: Steam cannot be
     *  reached. codes: what the player enters; an empty one only wakes this up. awayMs: how long the network may be gone,
     *  as it is when a phone changes networks while the player is in the Steam app. */
    static SteamSession.Login wait(Steam steam, Allowed allowed, Listener listener, BlockingQueue<String> codes, long everyMs, long waitMs, long awayMs)
            throws IOException, InterruptedException, TimeoutException {
        if (!allowed.nothing && !allowed.approval && !allowed.appCode && !allowed.emailCode) throw new RefusedException(Refusal.UNSUPPORTED, null);
        /* An account has either the Steam app or emails; the app wins if Steam ever names both. */
        boolean email = !allowed.appCode && !allowed.approval && allowed.emailCode;
        if (!allowed.nothing) {
            if (allowed.approval) listener.onApproval(allowed.appCode);
            else listener.onCode(email, false);
        }
        long start = System.nanoTime();
        String code = null;
        int lost = 0;
        for (boolean first = true; first || since(start) < waitMs; first = false) {
            if (code == null && !(first && allowed.nothing)) code = codes.poll(everyMs, TimeUnit.MILLISECONDS);
            if (code != null && code.isEmpty()) code = null;
            try {
                if (code != null) {
                    try { steam.send(code, email); }
                    catch (AnswerException e) {
                        if (temporary(e.result) || over(e.result) || refusal(e.result) == Refusal.TOO_MANY) throw e;
                        /* The approval came while the code was typed: the poll below brings the sign-in. */
                        if (e.result != EResult.DuplicateRequest) {
                            code = null;
                            listener.onCode(email, true);
                            continue;
                        }
                    }
                    code = null;
                }
                SteamSession.Login login = steam.poll();
                if (login != null) return login;
                lost = 0;
            } catch (AnswerException e) {
                if (refusal(e.result) == Refusal.TOO_MANY) throw new RefusedException(Refusal.TOO_MANY, e.result);
                if (over(e.result)) throw new TimeoutException("the sign-in was refused or is over");
                /* A code is kept: it is sent again over the new connection. */
                if (++lost > LOST_IN_A_ROW) throw new IOException("Steam cannot be reached");
                for (long gone = System.nanoTime(); !steam.again(); ) {
                    if (since(start) >= waitMs) break;
                    if (since(gone) >= awayMs) throw new IOException("Steam cannot be reached");
                }
            }
        }
        throw new TimeoutException("no approval in the Steam app");
    }

    private static long since(long nanos) { return (System.nanoTime() - nanos) / 1000000L; }
}
