package port.launcher;

import com.google.protobuf.ByteString;
import com.google.protobuf.GeneratedMessage;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.protobufs.steamclient.Enums.ECloudStoragePersistState;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_AppFileInfo;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientDeleteFile_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_CompleteAppUploadBatch_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.ClientCloudFileUploadBlockDetails;
import in.dragonbra.javasteam.rpc.service.Cloud;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse;
import in.dragonbra.javasteam.types.AsyncJobSingle;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** The app's cloud files of the logged-on account: Remote Storage, and with folders those of the PC's folders (Auto-Cloud) too. It uses Steam's cloud service itself, not JavaSteam's
 *  SteamCloud: that one drops the result code, so a refused listing would look like an empty cloud. */
final class SteamFiles implements CloudSync.Cloud {
    private static final int OK = 200, ALL_PLATFORMS = -1, WINDOWS = 1, POST = 3, PUT = 4, TIMEOUT_MS = 15000;
    private static final long MAX_BYTES = 100L << 20;

    private final SteamSession session;
    private final Cloud service;
    private final int app;
    private final boolean folders;
    private final String device;
    private long build;
    /** What systems a file in a PC's folder is for, as Steam lists it: replacing it changes that for nobody. */
    private final Map<String, Integer> platforms = new HashMap<>();
    private final CloudSync.Fetching fetching;
    private volatile HttpURLConnection open;
    private volatile boolean stopped, sending;

    SteamFiles(SteamSession session, int app, boolean folders, String device, CloudSync.Fetching fetching) {
        this.session = session;
        this.fetching = fetching;
        this.app = app;
        this.folders = folders;
        this.device = device;
        service = session.client().getHandler(SteamUnifiedMessages.class).createService(Cloud.class);
    }

    /** Whether saves are on their way to Steam: ending that now could leave a mixed set there. */
    boolean sending() { return sending; }

    /** Ends a transfer another thread waits for. */
    void stop() {
        stopped = true;
        HttpURLConnection connection = open;
        if (connection != null) connection.disconnect();
    }

    private <B extends GeneratedMessage.Builder<B>> B call(String what, AsyncJobSingle<ServiceMethodResponse<B>> job)
        throws IOException, InterruptedException {
        ServiceMethodResponse<B> answer = session.answer(job.toFuture());
        if (answer.getResult() != EResult.OK) throw new IOException("Steam refused to " + what + ": " + answer.getResult());
        return answer.getBody();
    }

    @Override public List<CloudSync.Entry> list() throws IOException, InterruptedException {
        CCloud_GetAppFileChangelist_Response answer = call("list the files", service.getAppFileChangelist(
            CCloud_GetAppFileChangelist_Request.newBuilder().setAppid(app).setSyncedChangeNumber(0).build())).build();
        if (answer.getIsOnlyDelta()) throw new IOException("Steam listed only changes");
        build = answer.getAppBuildidHwm();
        List<CloudSync.Entry> files = new ArrayList<>();
        for (CCloud_AppFileInfo file : answer.getFilesList()) {
            /* Deleted, or forgotten: kept on some PC but no longer in the cloud. */
            if (file.getPersistState() != ECloudStoragePersistState.k_ECloudStoragePersistStatePersisted) continue;
            String prefix = "";
            if (file.hasPathPrefixIndex() && file.getPathPrefixIndex() < answer.getPathPrefixesCount())
                prefix = answer.getPathPrefixes(file.getPathPrefixIndex());
            /* Auto-Cloud: files of a folder of the PC ("%WinMyDocuments%..."), not of Remote Storage. */
            if (prefix.startsWith("%") && !folders) continue;
            if (folders && file.getPlatformsToSync() != 0) platforms.put(prefix + file.getFileName(), file.getPlatformsToSync());
            files.add(new CloudSync.Entry(prefix + file.getFileName(), hex(file.getShaFile()), file.getRawFileSize(), file.getTimeStamp() * 1000L));
        }
        return files;
    }

    @Override public void fetching(long total) { fetching.begin(total); }

    @Override public void download(CloudSync.Entry entry, File to) throws IOException, InterruptedException {
        CCloud_ClientFileDownload_Response answer = call("send a file", service.clientFileDownload(
            CCloud_ClientFileDownload_Request.newBuilder().setAppid(app).setFilename(entry.name).build())).build();
        if (answer.getEncrypted() || !answer.getUseHttps() || answer.getUrlHost().isEmpty()) throw new IOException("a download in an unknown form");
        if (entry.size > MAX_BYTES) throw new IOException("a cloud file is too large");
        HttpURLConnection connection = connect(answer.getUrlHost() + answer.getUrlPath());
        try {
            for (CCloud_ClientFileDownload_Response.HTTPHeaders h : answer.getRequestHeadersList()) connection.setRequestProperty(h.getName(), h.getValue());
            if (connection.getResponseCode() != OK) throw new IOException("a download failed: " + connection.getResponseCode());
            try (InputStream body = connection.getInputStream(); FileOutputStream out = new FileOutputStream(to)) {
                InputStream in = body;
                /* Files that shrink are sent as a ZIP with one entry. */
                if (answer.getFileSize() != answer.getRawFileSize()) {
                    ZipInputStream zip = new ZipInputStream(body);
                    ZipEntry only = zip.getNextEntry();
                    if (only == null) throw new IOException("a download in an unknown form");
                    in = zip;
                }
                byte[] buffer = new byte[1 << 16];
                long total = 0;
                for (int n; (n = in.read(buffer)) > 0; ) {
                    if (stopped || (total += n) > entry.size) throw new IOException("a download was cut off");
                    out.write(buffer, 0, n);
                    fetching.add(n);
                }
                out.getFD().sync();
            }
        } finally { done(connection); }
    }

    @Override public void send(Map<String, File> files, List<String> deleted, CloudSync.Sent sent) throws IOException, InterruptedException {
        CCloud_BeginAppUploadBatch_Response batch = call("begin an upload", service.beginAppUploadBatch(
            CCloud_BeginAppUploadBatch_Request.newBuilder().setAppid(app).setMachineName(device).addAllFilesToUpload(files.keySet())
                .addAllFilesToDelete(deleted).setClientId(session.clientId()).setAppBuildId(build).build())).build();
        EResult result = EResult.Fail;
        sending = true;
        try {
            for (Map.Entry<String, File> each : files.entrySet()) {
                upload(each.getKey(), each.getValue(), batch.getBatchId());
                sent.done(each.getKey());
            }
            for (String name : deleted) {
                call("delete a file", service.clientDeleteFile(CCloud_ClientDeleteFile_Request.newBuilder().setAppid(app).setFilename(name)
                    .setIsExplicitDelete(true).setUploadBatchId(batch.getBatchId()).build()));
                sent.done(name);
            }
            result = EResult.OK;
        } finally {
            /* Also after a failure, so that Steam does not wait for the rest; what failed is what the caller hears of. */
            try {
                call("end an upload", service.completeAppUploadBatchBlocking(CCloud_CompleteAppUploadBatch_Request.newBuilder().setAppid(app)
                    .setBatchId(batch.getBatchId()).setBatchEresult(result.code()).build()));
            } catch (IOException e) {
                if (result == EResult.OK) throw e;
            } finally { sending = false; }
        }
    }

    private void upload(String name, File file, long batch) throws IOException, InterruptedException {
        byte[] data = Files.readAllBytes(file.toPath());
        Integer listed = platforms.get(name);
        int systems = listed != null ? listed : folders && name.startsWith("%") ? WINDOWS : ALL_PLATFORMS;
        ByteString sha = ByteString.copyFrom(bytes(CloudSync.sha(data)));
        CCloud_ClientBeginFileUpload_Response answer = call("take a file", service.clientBeginFileUpload(
            CCloud_ClientBeginFileUpload_Request.newBuilder().setAppid(app).setFileSize(data.length).setRawFileSize(data.length).setFileSha(sha)
                .setTimeStamp(file.lastModified() / 1000L).setFilename(name).setPlatformsToSync(systems).setCanEncrypt(false)
                .setIsSharedFile(false).setUploadBatchId(batch).build())).build();
        boolean arrived = false;
        try {
            if (answer.getEncryptFile()) throw new IOException("Steam wants an upload in an unknown form");
            for (ClientCloudFileUploadBlockDetails block : answer.getBlockRequestsList()) put(block, data);
            arrived = true;
        } finally {
            CCloud_ClientCommitFileUpload_Request commit = CCloud_ClientCommitFileUpload_Request.newBuilder().setTransferSucceeded(arrived)
                .setAppid(app).setFileSha(sha).setFilename(name).build();
            try {
                if (!call("keep a file", service.clientCommitFileUpload(commit)).build().getFileCommitted() && arrived)
                    throw new IOException("Steam did not keep a file");
            } catch (IOException e) {
                if (arrived) throw e;
            }
        }
    }

    private void put(ClientCloudFileUploadBlockDetails block, byte[] data) throws IOException {
        if (!block.getUseHttps()) throw new IOException("Steam wants an upload in an unknown form");
        byte[] body = block.getExplicitBodyData().toByteArray();
        int from = 0, length = body.length;
        if (length == 0) {
            body = data;
            from = (int) block.getBlockOffset();
            length = block.getBlockLength() > 0 ? block.getBlockLength() : data.length - from;
        }
        if (from < 0 || length < 0 || from + length > body.length) throw new IOException("Steam wants an upload in an unknown form");
        if (block.getHttpMethod() != PUT && block.getHttpMethod() != POST) throw new IOException("Steam wants an upload in an unknown form");
        HttpURLConnection connection = connect(block.getUrlHost() + block.getUrlPath());
        try {
            connection.setRequestMethod(block.getHttpMethod() == POST ? "POST" : "PUT");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(length);
            for (ClientCloudFileUploadBlockDetails.HTTPHeaders h : block.getRequestHeadersList())
                if (!"Content-Length".equalsIgnoreCase(h.getName())) connection.setRequestProperty(h.getName(), h.getValue());
            try (OutputStream out = connection.getOutputStream()) { out.write(body, from, length); }
            int code = connection.getResponseCode();
            if (code / 100 != 2) throw new IOException("an upload failed: " + code);
        } finally { done(connection); }
    }

    private HttpURLConnection connect(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("https://" + address).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setUseCaches(false);
        open = connection;
        if (stopped) { done(connection); throw new IOException("the sync was stopped"); }
        return connection;
    }

    private void done(HttpURLConnection connection) {
        open = null;
        connection.disconnect();
    }

    private static String hex(ByteString sha) {
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.toByteArray()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    private static byte[] bytes(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; ++i) result[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return result;
    }
}
