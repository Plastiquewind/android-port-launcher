package port.launcher;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.DepotKeyCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import in.dragonbra.javasteam.types.KeyValue;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import kotlinx.coroutines.Deferred;
import kotlinx.coroutines.GlobalScope;
import kotlinx.coroutines.future.FutureKt;
import org.json.JSONArray;
import org.json.JSONObject;

/** Asks Steam what a part of the game consists of: the files of its depots as the public version has them, their keys and
 *  the servers that hold them. The session is needed only for that, not while the pieces are fetched. */
final class SteamDepot {
    private static final String BRANCH = "public";
    private static final int MANIFEST_SERVERS = 4;

    /** What a Download needs, and what the player is asked with. */
    static final class Plan {
        final List<Download.Item> items = new ArrayList<>();
        final List<String> servers = new ArrayList<>();
        /** Which version this is: each depot's manifest. */
        final Map<Integer, String> manifests = new LinkedHashMap<>();
        /** Bytes over the network and on the device. */
        long packed, size;

        String version() {
            StringBuilder all = new StringBuilder();
            for (Map.Entry<Integer, String> depot : manifests.entrySet())
                all.append(all.length() == 0 ? "" : ",").append(depot.getKey()).append(':').append(depot.getValue());
            return all.toString();
        }
    }

    /** The version of each depot that port.json says the port was tested with (app.steam.tested). */
    static Map<Integer, String> tested(JSONObject steam) {
        Map<Integer, String> tested = new HashMap<>();
        JSONObject all = steam == null ? null : steam.optJSONObject("tested");
        if (all != null) for (Iterator<String> i = all.keys(); i.hasNext(); ) {
            String depot = i.next();
            tested.put(Integer.parseInt(depot), all.optString(depot));
        }
        return tested;
    }

    /** The version when it is not the tested one, else empty. A depot whose tested version is not known is not compared. */
    static String untested(Map<Integer, String> tested, Plan plan) {
        for (Map.Entry<Integer, String> depot : plan.manifests.entrySet()) {
            String known = tested.get(depot.getKey());
            if (known != null && !known.equals(depot.getValue())) return plan.version();
        }
        return "";
    }

    private SteamDepot() { }

    /** The depots port.json names for a part (app.steam.depots, by "distribution/part" or by the part's id when only one
     *  has it); empty when it cannot be downloaded. */
    static List<Integer> depots(JSONObject steam, String distribution, String part) {
        List<Integer> ids = new ArrayList<>();
        JSONObject all = steam == null ? null : steam.optJSONObject("depots");
        JSONArray of = all == null ? null : all.optJSONArray(distribution + "/" + part);
        if (of == null && all != null) of = all.optJSONArray(part);
        if (of != null) for (int i = 0; i < of.length(); ++i) ids.add(of.optInt(i));
        return ids;
    }

    /** Blocks; the account must have the licences of the depots (SteamSession.licences). depots, moved, musts, adding: as choose() has them. */
    static Plan ask(SteamSession session, int app, Map<Integer, List<String>> depots, Map<Integer, String> moved, List<String> musts,
                    Spec.Part part, boolean adding) throws IOException, InterruptedException {
        KeyValue info = info(session, app);
        SteamApps apps = session.client().getHandler(SteamApps.class);
        SteamContent content = session.client().getHandler(SteamContent.class);
        List<Server> offered = session.answer(future(content.getServersForSteamPipe(null, null, GlobalScope.INSTANCE)));
        Plan plan = new Plan();
        List<Server> usable = usable(offered, app);
        for (Server server : usable) plan.servers.add(address(server));
        if (usable.isEmpty()) throw new IOException("Steam named no content server");
        List<DepotManifest> manifests = new ArrayList<>();
        List<Download.Depot> keys = new ArrayList<>();
        /* Not closed: that would end the session's own HTTP client, and with it every later request of the session. */
        Client cdn = new Client(session.client());
        for (int depot : depots.keySet()) {
            KeyValue open = info.get("depots").get(String.valueOf(depot)).get("manifests").get(BRANCH);
            String id = open.get("gid").asString();
            if (id == null) id = open.asString();
            if (id == null) throw new Failure(Failure.NOT_FOUND, "depot " + depot);
            DepotKeyCallback key = session.answer(apps.getDepotDecryptionKey(depot, app).toFuture());
            /* The licence does not cover this depot; asking again does not help. */
            if (key.getResult() == EResult.AccessDenied) throw new Failure(Failure.NOT_FOUND, "depot " + depot);
            if (key.getResult() != EResult.OK) throw new IOException("Steam refused a depot's key: " + key.getResult());
            manifests.add(manifest(session, cdn, content, app, depot, Long.parseUnsignedLong(id), usable, key.getDepotKey()));
            keys.add(new Download.Depot(depot, key.getDepotKey()));
            plan.manifests.put(depot, id);
        }
        List<String> to = new ArrayList<>();
        for (int depot : depots.keySet()) to.add(moved.get(depot));
        choose(plan, manifests, keys, new ArrayList<>(depots.values()), to, musts, part, adding);
        return plan;
    }

    private static <T> Future<T> future(Deferred<T> asked) { return FutureKt.asCompletableFuture(asked); }

    private static KeyValue info(SteamSession session, int app) throws IOException, InterruptedException {
        SteamApps apps = session.client().getHandler(SteamApps.class);
        Long token = session.answer(apps.picsGetAccessTokens(Collections.singletonList(app), Collections.<Integer>emptyList()).toFuture())
            .getAppTokens().get(app);
        PICSRequest request = new PICSRequest(app, token == null ? 0L : token);
        for (PICSProductInfoCallback answer : session.answer(apps.picsGetProductInfo(Collections.singletonList(request),
                Collections.<PICSRequest>emptyList()).toFuture()).getResults()) {
            PICSProductInfo found = answer.getApps().get(app);
            if (found != null) return found.getKeyValues();
        }
        throw new IOException("Steam did not describe the game");
    }

    private static DepotManifest manifest(SteamSession session, Client cdn, SteamContent content, int app, int depot, long id,
                                          List<Server> servers, byte[] key) throws IOException, InterruptedException {
        IOException last = null;
        for (int i = 0; i < Math.min(MANIFEST_SERVERS, servers.size()); ++i) {
            /* A code is good for a few minutes only. */
            long code = session.answer(future(content.getManifestRequestCode(depot, app, id, BRANCH, null, GlobalScope.INSTANCE)));
            if (code == 0) {   /* refused; more than once is an answer */
                last = new Failure(Failure.NOT_FOUND, "depot " + depot);
                Thread.sleep(1000);
                continue;
            }
            try {
                DepotManifest manifest = session.answer(cdn.downloadManifestFuture(depot, id, code, servers.get(i), key));
                if (manifest != null && !manifest.getFilenamesEncrypted()) return manifest;
                last = new IOException("a depot's list of files cannot be read");
            } catch (IOException e) { last = e; }
        }
        throw last;
    }

    /** The servers anyone may use, over HTTPS only, in Steam's order. */
    static List<Server> usable(List<Server> offered, int app) {
        List<Server> usable = new ArrayList<>();
        for (Server s : offered) {
            if (s.getProtocol() != Server.ConnectionProtocol.HTTPS || s.getSteamChinaOnly() || s.getUseAsProxy()) continue;
            if (!"CDN".equals(s.getType()) && !"SteamCache".equals(s.getType())) continue;
            boolean allowed = s.getAllowedAppIds().length == 0;
            for (int id : s.getAllowedAppIds()) allowed |= id == app;
            if (allowed) usable.add(s);
        }
        return usable;
    }

    static String address(Server s) {
        String host = s.getVHost() == null || s.getVHost().isEmpty() ? s.getHost() : s.getVHost();
        return "https://" + host + (s.getPort() == 443 || s.getPort() <= 0 ? "" : ":" + s.getPort());
    }

    /** Of all files those that are wanted: by the part's paths, as an archive's would be chosen, or, from a depot with folders
     *  of its own (SteamVoices.depots), by these. adding: only such depots, for a game that is there already. A later depot's
     *  file replaces an earlier one's, and a folder spelled in two ways becomes one: Windows sees no difference, Android does. */
    static void choose(Plan plan, List<DepotManifest> manifests, List<Download.Depot> keys, List<List<String>> folders, Spec.Part part,
                       boolean adding) throws IOException {
        choose(plan, manifests, keys, folders, Collections.<String>nCopies(manifests.size(), null), Collections.<String>emptyList(), part, adding);
    }

    /** moved: for each depot the folder that all its files go into (SteamVoices.moved), or null. musts: what must be among the
     *  files beside what the part requires. */
    static void choose(Plan plan, List<DepotManifest> manifests, List<Download.Depot> keys, List<List<String>> folders, List<String> moved,
                       List<String> musts, Spec.Part part, boolean adding) throws IOException {
        boolean onlyMoved = adding;
        for (String to : moved) onlyMoved &= to != null;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < manifests.size(); ++i)
            for (FileData file : manifests.get(i).getFiles()) {
                String path = Install.relative(file.getFileName());
                if (path == null) throw new Failure(Failure.UNSAFE, file.getFileName());
                if (!path.isEmpty() && moved.get(i) == null && (adding || folders.get(i) == null))
                    names.add(Download.lower(path) + (file.getFlags().contains(EDepotFileFlag.Directory) ? "/" : ""));
            }
        String root = onlyMoved ? "" : adding ? above(names, folders) : Install.root(names, part);
        if (root == null) throw new Failure(Failure.NOT_FOUND, null);
        int above = root.split("/", -1).length - 1;
        Map<String, String> spelled = new HashMap<>();
        Map<String, FileData> files = new LinkedHashMap<>();
        Map<String, Download.Depot> from = new HashMap<>();
        for (int i = 0; i < manifests.size(); ++i)
            for (FileData file : manifests.get(i).getFiles()) {
                String path = Install.relative(file.getFileName());
                if (path.isEmpty() || file.getFlags().contains(EDepotFileFlag.Directory) || file.getFlags().contains(EDepotFileFlag.Symlink)) continue;
                String to = moved.get(i);
                if (to != null) {
                    if (!Install.wanted(path, part.needed)) continue;
                    path = spell(to + path, spelled);
                    files.put(path, file);
                    from.put(path, keys.get(i));
                    continue;
                }
                path = spell(path, spelled);   /* files that are not wanted have a say too, so that a folder's name never depends on the choice */
                if (!Download.lower(path).startsWith(root)) continue;
                path = Install.strip(path, above);
                if (path.isEmpty() || !Install.wanted(path, part.needed) || folders.get(i) != null && !below(path, folders.get(i))) continue;
                files.put(path, file);
                from.put(path, keys.get(i));
            }
        for (Map.Entry<String, FileData> each : files.entrySet()) {
            FileData file = each.getValue();
            List<ChunkData> chunks = new ArrayList<>(file.getChunks());
            chunks.sort(Comparator.comparingLong(ChunkData::getOffset));
            List<Download.Piece> pieces = new ArrayList<>();
            for (ChunkData c : chunks) {
                pieces.add(new Download.Piece(from.get(each.getKey()), Download.hex(c.getChunkID()), c.getOffset(), c.getUncompressedLength(),
                    c.getCompressedLength()));
                plan.packed += c.getCompressedLength();
            }
            plan.items.add(new Download.Item(each.getKey(), file.getTotalSize(), pieces));
            plan.size += file.getTotalSize();
        }
        /* Files, not only names of folders: the launcher would miss them in the finished game. */
        List<String> all = new ArrayList<>(musts);
        if (!adding) all.addAll(part.required);
        for (List<String> of : folders) if (of != null) all.addAll(of);
        for (String required : all) {
            String want = Download.lower(required);
            boolean found = false;
            for (Download.Item item : plan.items)
                found |= want.endsWith("/") ? Download.lower(item.path).startsWith(want) : Download.lower(item.path).equals(want);
            if (!found) throw new Failure(Failure.NOT_FOUND, required);
        }
    }

    private static boolean below(String path, List<String> folders) {
        for (String folder : folders) if (Download.lower(path).startsWith(Download.lower(folder))) return true;
        return false;
    }

    /** The folder ("" or "a/b/") of a depot in which these folders are, the uppermost of several; null when they are nowhere. */
    private static String above(List<String> names, List<List<String>> folders) {
        String best = null;
        int least = 0;
        for (List<String> of : folders) for (String folder : of) for (String name : names) {
            String want = Download.lower(folder);
            if (name.startsWith(want)) return "";
            int at = name.indexOf("/" + want);
            if (at < 0) continue;
            String root = name.substring(0, at + 1);
            int depth = root.split("/", -1).length;
            if (best != null && depth >= least) continue;
            best = root;
            least = depth;
        }
        return best;
    }

    /** The path with each of its folders, and itself, as they were spelled first. */
    private static String spell(String path, Map<String, String> spelled) {
        StringBuilder out = new StringBuilder();
        for (String name : path.split("/")) {
            if (out.length() > 0) out.append('/');
            String key = Download.lower(out + name), before = spelled.putIfAbsent(key, name);
            out.append(before == null ? name : before);
        }
        return out.toString();
    }
}
