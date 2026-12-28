package port.launcher;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** What the launcher keeps of a Steam sign-in, in files/launcher/steam.properties: the sign-in itself (account name and
 *  token) encrypted with a key that the Android Keystore holds and never hands out, and beside it what the card shows.
 *  The game is told the public name and the account's number, nothing else; the diagnostic report reads none of it. */
final class SteamAccount {
    static final String FILE = "steam";
    private static final String ALIAS = "launcher.steam", STORE = "AndroidKeyStore", LOGIN = "login", NAME = "name", OWNS = "owns",
        ENDED = "ended", REGION = "region", ID = "id", LICENCE = "licence.";
    private static final int NONCE_BYTES = 12, TAG_BITS = 128;

    /** Where the key is: the Keystore on a device, memory in the tests. */
    interface Keys {
        /** The key; when there is none, a new one with create, else null. */
        SecretKey get(boolean create) throws GeneralSecurityException, IOException;
        void delete() throws GeneralSecurityException, IOException;
    }

    /** What the card knows of the account. */
    static final class Status {
        boolean signedIn, ended;
        /** The public name; empty when unknown. */
        String name = "";
        /** Whether the account owns the game; null when Steam has not answered that yet. */
        Boolean owns;
    }

    private final File folder;
    private final Keys keys;

    SteamAccount(Context context) { this(State.folder(context), new DeviceKeys()); }
    SteamAccount(File folder, Keys keys) { this.folder = folder; this.keys = keys; }

    Status status() {
        Properties values = State.read(folder, FILE);
        Status s = new Status();
        s.signedIn = values.containsKey(LOGIN);
        s.ended = !s.signedIn && values.containsKey(ENDED);
        s.name = values.getProperty(NAME, "");
        String owns = values.getProperty(OWNS, "");
        s.owns = owns.isEmpty() ? null : (Boolean) "1".equals(owns);
        return s;
    }

    /** Keeps a new sign-in in place of the one before. */
    void save(SteamSession.Login login, String name, Boolean owns) throws IOException {
        final String sealed;
        try { sealed = seal(login); }
        catch (GeneralSecurityException | RuntimeException e) { throw new IOException("the Keystore refused: " + e.getClass().getSimpleName()); }
        if (!State.update(folder, FILE, values -> {
            values.clear();
            values.setProperty(LOGIN, sealed);
            describe(values, name, owns);
        })) throw new IOException("the sign-in could not be written");
    }

    /** What a later log-on answered; nothing changes when the player has signed out meanwhile. */
    void answered(String name, Boolean owns) {
        State.update(folder, FILE, values -> { if (values.containsKey(LOGIN)) describe(values, name, owns); });
    }

    /** Which apps the account has a licence for, as Steam last answered; one that is missing is not known. */
    Map<Integer, Boolean> licences() {
        Properties values = State.read(folder, FILE);
        Map<Integer, Boolean> has = new HashMap<>();
        for (String key : values.stringPropertyNames())
            if (key.startsWith(LICENCE)) has.put(Integer.parseInt(key.substring(LICENCE.length())), "1".equals(values.getProperty(key)));
        return has;
    }

    void licences(Map<Integer, Boolean> has) {
        State.update(folder, FILE, values -> {
            if (values.containsKey(LOGIN)) for (Map.Entry<Integer, Boolean> one : has.entrySet())
                values.setProperty(LICENCE + one.getKey(), one.getValue() ? "1" : "0");
        });
    }

    /** Steam's number for where the player is, from the last log-on: the next one gets servers nearby. 0: not known. */
    int region() { return (int) State.getLong(State.read(folder, FILE), REGION, 0); }

    void region(int region) {
        if (region <= 0 || region == region()) return;
        State.update(folder, FILE, values -> { if (values.containsKey(LOGIN)) values.setProperty(REGION, Integer.toString(region)); });
    }

    /** The account's public number (SteamID64), from the last log-on. */
    void id(String id) {
        if (id.isEmpty() || id.equals(State.read(folder, FILE).getProperty(ID))) return;
        State.update(folder, FILE, values -> { if (values.containsKey(LOGIN)) values.setProperty(ID, id); });
    }

    /** For the game's own Steam functions: who plays, as the last log-on answered, so also without a network. Both are
     *  empty when signed out or not known yet. */
    static Map<String, String> environment(Context context) { return environment(State.folder(context)); }

    static Map<String, String> environment(File folder) {
        Properties values = State.read(folder, FILE);
        boolean signedIn = values.containsKey(LOGIN);
        Map<String, String> told = new HashMap<>();
        told.put("PORT_STEAM_NAME", signedIn ? values.getProperty(NAME, "") : "");
        told.put("PORT_STEAM_ID", signedIn ? values.getProperty(ID, "") : "");
        return told;
    }

    private static void describe(Properties values, String name, Boolean owns) {
        if (!name.isEmpty()) values.setProperty(NAME, name);
        if (owns != null) values.setProperty(OWNS, owns ? "1" : "0");
    }

    /** The kept sign-in. Null when there is none, or when it cannot be read any more (its key is gone, the file was
     *  changed), which ends it. IOException when the Keystore does not answer now: then nothing is thrown away. */
    SteamSession.Login login() throws IOException {
        String sealed = State.read(folder, FILE).getProperty(LOGIN);
        if (sealed == null) return null;
        try {
            SecretKey key = keys.get(false);
            if (key != null) return open(key, sealed);
        } catch (BadPaddingException | KeyPermanentlyInvalidatedException | IllegalArgumentException lost) {
            Work.warn("steam sign-in unreadable: " + lost.getClass().getSimpleName(), null);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("the Keystore does not answer: " + e.getClass().getSimpleName());
        }
        end(sealed);
        return null;
    }

    /** The sign-in is no longer good: it is deleted, and the card asks for a new one. */
    void end() { end(State.read(folder, FILE).getProperty(LOGIN)); }

    /** Only the sign-in meant: one that was signed out or replaced meanwhile is left as it is. */
    private void end(String sealed) {
        boolean[] ended = {false};
        State.update(folder, FILE, values -> {
            if (sealed == null || !sealed.equals(values.getProperty(LOGIN))) return;
            values.clear();
            values.setProperty(ENDED, "1");
            ended[0] = true;
        });
        if (ended[0]) deleteKey();
    }

    void signOut() throws IOException {
        if (!State.update(folder, FILE, Properties::clear)) throw new IOException("the sign-in could not be deleted");
        deleteKey();
    }

    /** The encrypted sign-in is gone already, so a key that stays behind opens nothing. */
    private void deleteKey() {
        try { keys.delete(); }
        catch (GeneralSecurityException | IOException | RuntimeException e) { Work.warn("steam key: " + e.getClass().getSimpleName(), null); }
    }

    private String seal(SteamSession.Login login) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, keys.get(true));
        byte[] nonce = cipher.getIV(), body = cipher.doFinal((login.account + "\n" + login.token).getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[nonce.length + body.length];
        System.arraycopy(nonce, 0, all, 0, nonce.length);
        System.arraycopy(body, 0, all, nonce.length, body.length);
        return Base64.getEncoder().encodeToString(all);
    }

    private static SteamSession.Login open(SecretKey key, String sealed) throws GeneralSecurityException {
        byte[] all = Base64.getDecoder().decode(sealed);
        if (all.length <= NONCE_BYTES) throw new IllegalArgumentException("too short");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, all, 0, NONCE_BYTES));
        String text = new String(cipher.doFinal(all, NONCE_BYTES, all.length - NONCE_BYTES), StandardCharsets.UTF_8);
        int line = text.indexOf('\n');
        if (line < 0) throw new IllegalArgumentException("not a sign-in");
        return new SteamSession.Login(text.substring(0, line), text.substring(line + 1));
    }

    private static final class DeviceKeys implements Keys {
        private static KeyStore store() throws GeneralSecurityException, IOException {
            KeyStore store = KeyStore.getInstance(STORE);
            store.load(null);
            return store;
        }

        @Override public SecretKey get(boolean create) throws GeneralSecurityException, IOException {
            SecretKey key = (SecretKey) store().getKey(ALIAS, null);
            if (key != null || !create) return key;
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
            return generator.generateKey();
        }

        @Override public void delete() throws GeneralSecurityException, IOException { store().deleteEntry(ALIAS); }
    }
}
