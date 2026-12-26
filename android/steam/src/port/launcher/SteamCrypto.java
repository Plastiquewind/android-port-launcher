package port.launcher;

import java.security.Provider;
import java.security.Security;
import java.util.LinkedHashSet;
import java.util.Set;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** The "BC" security provider JavaSteam asks for by name. Android's own provider of that name refuses the ciphers of
 *  Steam's protocol, but Android's TLS needs its key store and certificate checks. So this one offers everything
 *  Android's does, and takes only ciphers and digests from the packaged Bouncy Castle. */
final class SteamCrypto extends Provider {
    private static final String NAME = "BC";

    private final transient Provider platform, packaged;

    SteamCrypto(Provider platform, Provider packaged) {
        super(NAME, 1.0, "Android's BC with the ciphers of the packaged one");
        this.platform = platform;
        this.packaged = packaged;
    }

    private static boolean replaced(String type) { return "Cipher".equals(type) || "MessageDigest".equals(type); }

    @Override public Service getService(String type, String algorithm) {
        return (replaced(type) ? packaged : platform).getService(type, algorithm);
    }

    @Override public Set<Service> getServices() {
        Set<Service> all = new LinkedHashSet<>();
        for (Service service : platform.getServices()) if (!replaced(service.getType())) all.add(service);
        for (Service service : packaged.getServices()) if (replaced(service.getType())) all.add(service);
        return all;
    }

    /** In this process only, and in the place of the one before, so that nothing else finds another provider first. */
    static synchronized void install() {
        Provider[] all = Security.getProviders();
        for (int i = 0; i < all.length; ++i) {
            if (!NAME.equals(all[i].getName())) continue;
            if (all[i] instanceof SteamCrypto || all[i] instanceof BouncyCastleProvider) return;
            Provider merged = new SteamCrypto(all[i], new BouncyCastleProvider());
            Security.removeProvider(NAME);
            Security.insertProviderAt(merged, i + 1);
            return;
        }
        Security.addProvider(new BouncyCastleProvider());
    }
}
