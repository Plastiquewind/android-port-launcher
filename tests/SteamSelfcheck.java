package port.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStoreException;
import java.security.Provider;
import java.util.Collections;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** The Steam card's logic that runs without a device: how a sign-in is kept, and the texts. */
public final class SteamSelfcheck {
    private static int checks, failures;

    private static void check(boolean condition, String what) {
        ++checks;
        if (!condition) { ++failures; System.out.println("FAIL " + what); }
    }

    /** Stands in for the Android Keystore. */
    private static final class MemoryKeys implements SteamAccount.Keys {
        SecretKey key;
        boolean broken;

        @Override public SecretKey get(boolean create) throws GeneralSecurityException {
            if (broken) throw new KeyStoreException("not now");
            if (key == null && create) {
                KeyGenerator generator = KeyGenerator.getInstance("AES");
                generator.init(256);
                key = generator.generateKey();
            }
            return key;
        }

        int deleted;

        @Override public void delete() { key = null; ++deleted; }
    }

    public static void main(String[] args) throws Exception {
        File folder = new File(args[0]);
        account(folder);
        File clouds = new File(folder, "cloud");
        clouds.mkdirs();
        int[] sync = CloudSyncSelfcheck.run(clouds);
        checks += sync[0];
        failures += sync[1];
        crypto();
        texts();
        System.out.println("Steam: " + checks + " checks, " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static String file(File folder) throws IOException {
        return new String(Files.readAllBytes(new File(folder, "steam.properties").toPath()), StandardCharsets.ISO_8859_1);
    }

    private static void account(File folder) throws IOException {
        MemoryKeys keys = new MemoryKeys();
        SteamAccount account = new SteamAccount(folder, keys);
        SteamSession.Login login = new SteamSession.Login("login_name", "eyJ0.secret-token");
        check(!account.status().signedIn && !account.status().ended && account.login() == null, "signed out at first");
        check(!account.status().ended, "asking for a sign-in that never was ends nothing");

        account.save(login, "Публичное имя", true);
        SteamAccount.Status status = account.status();
        check(status.signedIn && "Публичное имя".equals(status.name) && Boolean.TRUE.equals(status.owns), "the card's view of the account");
        String first = file(folder);
        check(!first.contains("login_name") && !first.contains("secret-token"), "neither the login name nor the token is readable in the file");
        SteamSession.Login read = new SteamAccount(folder, keys).login();
        check(read != null && "login_name".equals(read.account) && "eyJ0.secret-token".equals(read.token), "the sign-in comes back");
        check(!String.valueOf(read).contains("login_name") && !String.valueOf(read).contains("token"), "a logged sign-in shows nothing");
        account.save(login, "", null);
        check(!first.equals(file(folder)), "every encryption has its own nonce");
        check(account.status().name.isEmpty() && account.status().owns == null, "a new sign-in takes nothing over from the one before");

        account.answered("Name", false);
        check("Name".equals(account.status().name) && Boolean.FALSE.equals(account.status().owns), "a later answer is kept");
        account.answered("", true);
        check("Name".equals(account.status().name), "an unknown name keeps the known one");

        keys.broken = true;
        try { account.login(); check(false, "a Keystore that does not answer is an error"); }
        catch (IOException expected) { check(!expected.getMessage().contains("login_name"), "without the account in it"); }
        try { account.save(login, "Other", true); check(false, "a sign-in that cannot be encrypted is refused"); }
        catch (IOException expected) { check("Name".equals(account.status().name), "and leaves the one before"); }
        keys.broken = false;
        check(account.login() != null, "a Keystore that did not answer cost nothing");

        final String[] sealed = new String[1];
        State.update(folder, SteamAccount.FILE, values -> {
            sealed[0] = values.getProperty("login");
            char at = sealed[0].charAt(30);
            values.setProperty("login", sealed[0].substring(0, 30) + (at == 'A' ? 'B' : 'A') + sealed[0].substring(31));
        });
        check(account.login() == null, "a changed file gives no sign-in");
        check(account.status().ended && !account.status().signedIn && keys.key == null, "and ends it with its key");
        for (String bad : new String[] {"", "AAAA", "not base64!"}) {
            account.save(login, "Name", true);
            State.update(folder, SteamAccount.FILE, values -> values.setProperty("login", bad));
            check(account.login() == null && account.status().ended, "unusable sign-in: '" + bad + "'");
        }

        account.save(login, "Name", true);
        keys.key = null;
        check(account.login() == null && account.status().ended, "without its key the sign-in is over");

        account.save(login, "Name", true);
        check(!account.status().ended, "signing in again clears that");
        account.signOut();
        status = account.status();
        check(!status.signedIn && !status.ended && status.name.isEmpty() && status.owns == null && keys.key == null, "signing out leaves nothing");
        int deleted = keys.deleted;
        account.end();
        check(!account.status().ended && keys.deleted == deleted, "a sign-in that is gone cannot end");
        account.answered("Late", true);
        check(account.status().name.isEmpty(), "an answer after signing out is dropped");
    }

    /** Android's provider keeps what its TLS needs, and gives up only its ciphers and digests. */
    private static final class Platform extends Provider {
        Platform() {
            super("BC", 1.0, "stands in for Android's");
            for (String[] s : new String[][] {{"KeyStore", "BKS"}, {"CertPathValidator", "PKIX"}, {"Cipher", "AES"}})
                putService(new Service(this, s[0], s[1], "platform." + s[1], Collections.<String>emptyList(), null));
        }
    }

    private static void crypto() throws GeneralSecurityException {
        Provider merged = new SteamCrypto(new Platform(), new BouncyCastleProvider());
        check("platform.BKS".equals(merged.getService("KeyStore", "BKS").getClassName()), "the platform's key store stays");
        check("platform.PKIX".equals(merged.getService("CertPathValidator", "PKIX").getClassName()), "and its certificate checks");
        check(!"platform.AES".equals(merged.getService("Cipher", "AES").getClassName()), "ciphers come from the packaged provider");
        check(merged.getServices().stream().anyMatch(s -> "BKS".equals(s.getAlgorithm())), "the list names them too");
        check(merged.getService("Cipher", "RSA") != null && merged.getService("MessageDigest", "SHA-1") != null, "all that the protocol uses");
    }

    private static void texts() {
        check(SteamTexts.TEXTS.length == SteamTexts.LAST + 1, "one row per text id");
        for (int i = 0; i < SteamTexts.TEXTS.length; ++i) {
            String[] row = SteamTexts.TEXTS[i];
            check(row.length == Texts.LANGUAGES.length, "row " + i + " has every language");
            for (String text : row)
                check(!text.isEmpty() && text.split("%", -1).length == row[0].split("%", -1).length, "row " + i + ": " + text);
        }
    }
}
