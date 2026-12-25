package dev.pulsar.home;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Self-contained zero-dependency SMB 2.0.2 / 2.1 / 3.0 / 3.0.2 client (MS-SMB2 + NTLMv2 + SPNEGO).
 * Supports:
 * - Share enumeration via IPC$ / srvsvc NetrShareEnum (when share name is left blank)
 * - Directory listing (QUERY_DIRECTORY FileIdBothDirectoryInformation)
 * - Random-access high-throughput READ (up to 512 KB/PDU with multi-credit charging) for LanStreamProxy
 * - NTLMv2 authentication, Guest/Anonymous fallback, SMB2 HMAC-SHA256 & SMB3 AES-128-CMAC signing
 */
public final class Smb2Client {
    private static final int SMB2_MAGIC = 0x424D53FE; // \xFESMB (little-endian)
    private static final int HDR_LEN = 64;

    private static final short CMD_NEGOTIATE       = 0x0000;
    private static final short CMD_SESSION_SETUP   = 0x0001;
    private static final short CMD_LOGOFF          = 0x0002;
    private static final short CMD_TREE_CONNECT    = 0x0003;
    private static final short CMD_TREE_DISCONNECT = 0x0004;
    private static final short CMD_CREATE          = 0x0005;
    private static final short CMD_CLOSE           = 0x0006;
    private static final short CMD_READ            = 0x0008;
    private static final short CMD_IOCTL           = 0x000B;
    private static final short CMD_QUERY_DIRECTORY = 0x000E;

    private static final int STATUS_SUCCESS                    = 0x00000000;
    private static final int STATUS_MORE_PROCESSING_REQUIRED   = 0xC0000016;
    private static final int STATUS_NO_MORE_FILES              = 0x80000006;
    private static final int STATUS_END_OF_FILE                = 0xC0000011;
    private static final int STATUS_BUFFER_OVERFLOW            = 0x80000005;

    private static final int FLAGS_SIGNED = 0x00000008;

    private static final int FILE_ATTRIBUTE_DIRECTORY = 0x00000010;
    private static final int FSCTL_PIPE_TRANSCEIVE    = 0x0011C017;

    private static final byte[] SPNEGO_OID = { 0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02 };
    private static final byte[] NTLMSSP_OID = {
        0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04, 0x01, (byte) 0x82, 0x37, 0x02, 0x02, 0x0a
    };

    // =========================================================================
    // Public High-Level API
    // =========================================================================

    /** List shares when shareName is empty, or list directory entries inside shareName. */
    public static List<LanServerConfig.MediaItem> list(LanServerConfig cfg, String shareName, String relPath)
            throws IOException {
        String share = (shareName != null && !shareName.trim().isEmpty())
            ? shareName.trim()
            : (cfg.shareOrPath == null ? "" : trimSlashes(cfg.shareOrPath));
        if (share.isEmpty()) {
            return listShares(cfg);
        }
        try (SmbSession s = SmbSession.connect(cfg)) {
            int treeId = s.treeConnect(share);
            try {
                return s.listDirectory(treeId, share, relPath);
            } finally {
                s.treeDisconnect(treeId);
            }
        }
    }

    /** Enumerate non-hidden disk shares on an SMB server using IPC$ + srvsvc NetrShareEnum. */
    public static List<LanServerConfig.MediaItem> listShares(LanServerConfig cfg) throws IOException {
        try (SmbSession s = SmbSession.connect(cfg)) {
            int treeId = s.treeConnect("IPC$");
            try {
                byte[] fileId = s.openPipe(treeId, "srvsvc");
                try {
                    s.rpcBindSrvsvc(treeId, fileId);
                    List<String> names = s.rpcNetShareEnum(treeId, fileId, cfg.host.trim());
                    List<LanServerConfig.MediaItem> out = new ArrayList<>();
                    for (String sh : names) {
                        out.add(new LanServerConfig.MediaItem(sh, "", true, -1L, "", "", sh));
                    }
                    Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
                    return out;
                } finally {
                    s.closeFile(treeId, fileId);
                }
            } finally {
                s.treeDisconnect(treeId);
            }
        }
    }

    /** Create a LanStreamProxy SourceFactory backed by random-access SMB2 READ. */
    public static LanStreamProxy.SourceFactory createProxySource(LanServerConfig cfg, LanServerConfig.MediaItem item) {
        final String share = !item.shareName.isEmpty() ? item.shareName : trimSlashes(cfg.shareOrPath);
        final String smbPath = toSmbPath(item.path);
        return new LanStreamProxy.SourceFactory() {
            @Override public long getSize() throws IOException {
                if (item.sizeBytes > 0) return item.sizeBytes;
                try (SmbSession s = SmbSession.connect(cfg)) {
                    int treeId = s.treeConnect(share);
                    try {
                        OpenResult or = s.openFile(treeId, smbPath, false);
                        s.closeFile(treeId, or.fileId);
                        return or.endOfFile;
                    } finally {
                        s.treeDisconnect(treeId);
                    }
                }
            }

            @Override public String getMimeType() {
                return LanServerConfig.guessMimeType(item.name);
            }

            @Override public String getDisplayName() {
                return item.name;
            }

            @Override public LanStreamProxy.RemoteStream openAt(long startOffset) throws IOException {
                SmbSession s = SmbSession.connect(cfg);
                int treeId = 0;
                byte[] fileId = null;
                try {
                    treeId = s.treeConnect(share);
                    OpenResult or = s.openFile(treeId, smbPath, false);
                    fileId = or.fileId;
                    final int tid = treeId;
                    final byte[] fid = fileId;
                    final long fileSize = or.endOfFile;
                    return new LanStreamProxy.RemoteStream() {
                        private long pos = startOffset;
                        @Override public int read(byte[] buf, int off, int len) throws IOException {
                            if (fileSize >= 0 && pos >= fileSize) return -1;
                            int maxChunk = Math.min(len, Math.min(s.maxReadSize, 512 * 1024));
                            if (fileSize >= 0 && pos + maxChunk > fileSize) {
                                maxChunk = (int) (fileSize - pos);
                            }
                            if (maxChunk <= 0) return -1;
                            byte[] data = s.readFile(tid, fid, pos, maxChunk);
                            if (data == null || data.length == 0) return -1;
                            System.arraycopy(data, 0, buf, off, data.length);
                            pos += data.length;
                            return data.length;
                        }
                        @Override public void close() {
                            try { s.closeFile(tid, fid); } catch (Throwable ignored) {}
                            try { s.treeDisconnect(tid); } catch (Throwable ignored) {}
                            s.close();
                        }
                    };
                } catch (IOException e) {
                    if (fileId != null) try { s.closeFile(treeId, fileId); } catch (Throwable ignored) {}
                    if (treeId != 0) try { s.treeDisconnect(treeId); } catch (Throwable ignored) {}
                    s.close();
                    throw e;
                }
            }
        };
    }

    public static InputStream openSubtitleStream(LanServerConfig cfg, LanServerConfig.MediaItem item) throws IOException {
        LanStreamProxy.RemoteStream rs = createProxySource(cfg, item).openAt(0L);
        return new InputStream() {
            private final byte[] one = new byte[1];
            @Override public int read() throws IOException {
                int n = rs.read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xff);
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                return rs.read(b, off, len);
            }
            @Override public void close() throws IOException {
                rs.close();
            }
        };
    }

    // =========================================================================
    // SMB2 Session Implementation
    // =========================================================================

    private static final class OpenResult {
        final byte[] fileId;
        final long endOfFile;
        OpenResult(byte[] fileId, long endOfFile) {
            this.fileId = fileId;
            this.endOfFile = endOfFile;
        }
    }

    private static final class SmbResponse {
        final int status;
        final short command;
        final int creditsGranted;
        final int treeId;
        final long sessionId;
        final byte[] body;
        final byte[] raw;

        SmbResponse(byte[] raw) throws IOException {
            if (raw.length < HDR_LEN) throw new IOException("SMB2 响应头长度异常: " + raw.length);
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int magic = bb.getInt(0);
            if (magic != SMB2_MAGIC) throw new IOException("非 SMB2 协议响应 (magic=0x" + Integer.toHexString(magic) + ")");
            this.status = bb.getInt(8);
            this.command = bb.getShort(12);
            this.creditsGranted = bb.getShort(14) & 0xffff;
            this.treeId = bb.getInt(36);
            this.sessionId = bb.getLong(40);
            this.body = Arrays.copyOfRange(raw, HDR_LEN, raw.length);
            this.raw = raw;
        }
    }

    static final class SmbSession implements Closeable {
        private final Socket sock;
        private final InputStream in;
        private final OutputStream out;
        private final String host;
        private long nextMsgId = 0;
        private long sessionId = 0;
        private int dialect = 0x0202;
        int maxReadSize = 65536;
        private boolean signingRequired = false;
        private byte[] signingKey = null;

        private SmbSession(Socket sock, String host) throws IOException {
            this.sock = sock;
            this.host = host;
            this.in = new BufferedInputStream(sock.getInputStream(), 131072);
            this.out = new BufferedOutputStream(sock.getOutputStream(), 65536);
        }

        static SmbSession connect(LanServerConfig cfg) throws IOException {
            String host = cfg.host.trim();
            int port = cfg.effectivePort();
            Socket sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), 8000);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(20000);
            SmbSession s = new SmbSession(sock, host);
            try {
                s.negotiate();
                s.sessionSetup(cfg);
                return s;
            } catch (IOException e) {
                s.close();
                throw e;
            }
        }

        private void negotiate() throws IOException {
            // Negotiate SMB 2.0.2, 2.1, 3.0, 3.0.2
            short[] dialects = { 0x0202, 0x0210, 0x0300, 0x0302 };
            ByteBuffer body = ByteBuffer.allocate(36 + dialects.length * 2).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 36);              // StructureSize
            body.putShort((short) dialects.length); // DialectCount
            body.putShort((short) 0x0001);          // SecurityMode: signing enabled
            body.putShort((short) 0);               // Reserved
            body.putInt(0x00000004);                // Capabilities: LARGE_MTU
            byte[] clientGuid = new byte[16];
            new SecureRandom().nextBytes(clientGuid);
            body.put(clientGuid);
            body.putLong(0L);                       // ClientStartTime
            for (short d : dialects) body.putShort(d);

            SmbResponse resp = exchange(CMD_NEGOTIATE, 0, body.array(), 1, false);
            if (resp.status != STATUS_SUCCESS) {
                throw new IOException("SMB2 NEGOTIATE 失败: 0x" + Integer.toHexString(resp.status));
            }
            ByteBuffer rb = ByteBuffer.wrap(resp.body).order(ByteOrder.LITTLE_ENDIAN);
            int secMode = rb.getShort(2) & 0xffff;
            this.dialect = rb.getShort(4) & 0xffff;
            this.maxReadSize = Math.max(65536, rb.getInt(36));
            this.signingRequired = (secMode & 0x0002) != 0;
        }

        private void sessionSetup(LanServerConfig cfg) throws IOException {
            boolean anon = cfg.anonymous || cfg.username == null || cfg.username.trim().isEmpty();
            String user = anon ? "" : cfg.username.trim();
            String pass = anon ? "" : (cfg.password == null ? "" : cfg.password);
            String domain = (cfg.domain == null) ? "" : cfg.domain.trim();

            // Round 1: NTLMSSP_NEGOTIATE wrapped in SPNEGO NegTokenInit
            byte[] type1 = NtlmV2.buildType1();
            byte[] spnego1 = wrapSpnegoInit(type1);
            SmbResponse r1 = sendSessionSetup(spnego1);
            if (r1.status != STATUS_MORE_PROCESSING_REQUIRED && r1.status != STATUS_SUCCESS) {
                throw new IOException("SMB2 SESSION_SETUP(1) 失败: 0x" + Integer.toHexString(r1.status));
            }
            this.sessionId = r1.sessionId;
            if (r1.status == STATUS_SUCCESS) return;

            byte[] secBuf = extractSessionSetupSecBuf(r1);
            NtlmV2.Challenge chal = NtlmV2.parseChallenge(secBuf);
            NtlmV2.AuthResult auth = NtlmV2.buildType3(chal, domain, user, pass, anon);
            byte[] spnego3 = wrapSpnegoResp(auth.type3);

            SmbResponse r2 = sendSessionSetup(spnego3);
            if (r2.status != STATUS_SUCCESS) {
                if (r2.status == 0xC000006D) {
                    throw new IOException("SMB 登录认证失败：用户名或密码错误");
                }
                throw new IOException("SMB2 SESSION_SETUP(2) 失败: 0x" + Integer.toHexString(r2.status));
            }
            this.sessionId = r2.sessionId;
            if (!anon && auth.sessionBaseKey != null) {
                this.signingKey = deriveSigningKey(this.dialect, auth.sessionBaseKey);
            }
            // Check response SessionFlags: if guest/null session (0x01 or 0x02), signing is disabled
            if (r2.body.length >= 4) {
                int sFlags = ByteBuffer.wrap(r2.body).order(ByteOrder.LITTLE_ENDIAN).getShort(2) & 0xffff;
                if ((sFlags & 0x0003) != 0) {
                    this.signingRequired = false;
                    this.signingKey = null;
                }
            }
        }

        private SmbResponse sendSessionSetup(byte[] secBlob) throws IOException {
            ByteBuffer body = ByteBuffer.allocate(24 + secBlob.length).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 25);              // StructureSize
            body.put((byte) 0);                     // Flags
            body.put((byte) 0x01);                  // SecurityMode: signing enabled
            body.putInt(0);                         // Capabilities
            body.putInt(0);                         // Channel
            body.putShort((short) (HDR_LEN + 24));  // SecurityBufferOffset
            body.putShort((short) secBlob.length);  // SecurityBufferLength
            body.putLong(0L);                       // PreviousSessionId
            body.put(secBlob);
            return exchange(CMD_SESSION_SETUP, 0, body.array(), 1, false);
        }

        private static byte[] extractSessionSetupSecBuf(SmbResponse r) throws IOException {
            ByteBuffer rb = ByteBuffer.wrap(r.body).order(ByteOrder.LITTLE_ENDIAN);
            int offset = rb.getShort(4) & 0xffff;
            int len = rb.getShort(6) & 0xffff;
            if (offset < HDR_LEN || offset + len > r.raw.length) {
                throw new IOException("SMB2 SecurityBuffer 越界");
            }
            return Arrays.copyOfRange(r.raw, offset, offset + len);
        }

        int treeConnect(String shareName) throws IOException {
            String unc = "\\\\" + host + "\\" + shareName;
            byte[] pathBytes = unc.getBytes(StandardCharsets.UTF_16LE);
            ByteBuffer body = ByteBuffer.allocate(8 + pathBytes.length).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 9);               // StructureSize
            body.putShort((short) 0);               // Reserved/Flags
            body.putShort((short) (HDR_LEN + 8));   // PathOffset
            body.putShort((short) pathBytes.length);// PathLength
            body.put(pathBytes);

            SmbResponse resp = exchange(CMD_TREE_CONNECT, 0, body.array(), 1, true);
            if (resp.status != STATUS_SUCCESS) {
                if (resp.status == 0xC00000CC) throw new IOException("共享目录不存在: " + shareName);
                if (resp.status == 0xC0000022) throw new IOException("无权访问共享目录: " + shareName);
                throw new IOException("SMB2 TREE_CONNECT(" + shareName + ") 失败: 0x" + Integer.toHexString(resp.status));
            }
            return resp.treeId;
        }

        void treeDisconnect(int treeId) {
            try {
                ByteBuffer body = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
                body.putShort((short) 4);
                body.putShort((short) 0);
                exchange(CMD_TREE_DISCONNECT, treeId, body.array(), 1, true);
            } catch (Throwable ignored) {}
        }

        OpenResult openFile(int treeId, String smbPath, boolean directory) throws IOException {
            byte[] nameBytes = (smbPath == null || smbPath.isEmpty())
                ? new byte[0] : smbPath.getBytes(StandardCharsets.UTF_16LE);
            int bufLen = Math.max(1, nameBytes.length); // SMB2 CREATE requires at least 1 byte in Buffer
            ByteBuffer body = ByteBuffer.allocate(56 + bufLen).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 57);                                  // StructureSize
            body.put((byte) 0);                                         // SecurityFlags
            body.put((byte) 0);                                         // RequestedOplockLevel: NONE
            body.putInt(2);                                             // ImpersonationLevel: Impersonation
            body.putLong(0L);                                           // SmbCreateFlags
            body.putLong(0L);                                           // Reserved
            body.putInt(directory ? 0x00100081 : 0x00120089);           // DesiredAccess (READ_DATA|READ_ATTR|SYNCHRONIZE)
            body.putInt(directory ? FILE_ATTRIBUTE_DIRECTORY : 0x0080); // FileAttributes
            body.putInt(0x00000007);                                    // ShareAccess: R|W|D
            body.putInt(1);                                             // CreateDisposition: FILE_OPEN
            body.putInt(directory ? 0x00000001 : 0x00000040);           // CreateOptions: DIRECTORY vs NON_DIRECTORY
            body.putShort((short) (HDR_LEN + 56));                      // NameOffset
            body.putShort((short) nameBytes.length);                    // NameLength
            body.putInt(0);                                             // CreateContextsOffset
            body.putInt(0);                                             // CreateContextsLength
            if (nameBytes.length > 0) body.put(nameBytes);

            SmbResponse resp = exchange(CMD_CREATE, treeId, body.array(), 1, true);
            if (resp.status != STATUS_SUCCESS) {
                if (resp.status == 0xC0000022) throw new IOException("没有权限访问: " + smbPath);
                if (resp.status == 0xC0000034) throw new IOException("路径不存在: " + smbPath);
                throw new IOException("SMB2 CREATE 失败 (" + smbPath + "): 0x" + Integer.toHexString(resp.status));
            }
            ByteBuffer rb = ByteBuffer.wrap(resp.body).order(ByteOrder.LITTLE_ENDIAN);
            long eof = rb.getLong(48);
            byte[] fileId = Arrays.copyOfRange(resp.body, 64, 80);
            return new OpenResult(fileId, eof);
        }

        byte[] openPipe(int treeId, String pipeName) throws IOException {
            byte[] nameBytes = pipeName.getBytes(StandardCharsets.UTF_16LE);
            ByteBuffer body = ByteBuffer.allocate(56 + nameBytes.length).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 57);
            body.put((byte) 0);
            body.put((byte) 0);
            body.putInt(2);
            body.putLong(0L);
            body.putLong(0L);
            body.putInt(0x0012019F); // GENERIC_READ | GENERIC_WRITE style pipe access
            body.putInt(0);
            body.putInt(0x00000003); // FILE_SHARE_READ | FILE_SHARE_WRITE
            body.putInt(1);          // FILE_OPEN
            body.putInt(0);
            body.putShort((short) (HDR_LEN + 56));
            body.putShort((short) nameBytes.length);
            body.putInt(0);
            body.putInt(0);
            body.put(nameBytes);
            SmbResponse resp = exchange(CMD_CREATE, treeId, body.array(), 1, true);
            if (resp.status != STATUS_SUCCESS) {
                throw new IOException("打开 IPC$ 管道失败 (" + pipeName + "): 0x" + Integer.toHexString(resp.status));
            }
            return Arrays.copyOfRange(resp.body, 64, 80);
        }

        void closeFile(int treeId, byte[] fileId) {
            try {
                ByteBuffer body = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
                body.putShort((short) 24);
                body.putShort((short) 0);
                body.putInt(0);
                body.put(fileId, 0, 16);
                exchange(CMD_CLOSE, treeId, body.array(), 1, true);
            } catch (Throwable ignored) {}
        }

        List<LanServerConfig.MediaItem> listDirectory(int treeId, String shareName, String relPath) throws IOException {
            String dirSmbPath = toSmbPath(relPath);
            OpenResult dir = openFile(treeId, dirSmbPath, true);
            List<LanServerConfig.MediaItem> out = new ArrayList<>();
            try {
                byte[] pattern = "*".getBytes(StandardCharsets.UTF_16LE);
                boolean first = true;
                while (true) {
                    ByteBuffer body = ByteBuffer.allocate(32 + pattern.length).order(ByteOrder.LITTLE_ENDIAN);
                    body.putShort((short) 33);                  // StructureSize
                    body.put((byte) 0x25);                      // FileIdBothDirectoryInformation
                    body.put((byte) (first ? 0x01 : 0x00));     // Flags: RESTART_SCANS on first call
                    body.putInt(0);                             // FileIndex
                    body.put(dir.fileId, 0, 16);                // FileId
                    body.putShort((short) (HDR_LEN + 32));      // FileNameOffset
                    body.putShort((short) pattern.length);      // FileNameLength
                    body.putInt(65536);                         // OutputBufferLength
                    body.put(pattern);
                    first = false;

                    SmbResponse resp = exchange(CMD_QUERY_DIRECTORY, treeId, body.array(), 1, true);
                    if (resp.status == STATUS_NO_MORE_FILES) break;
                    if (resp.status != STATUS_SUCCESS) {
                        throw new IOException("SMB2 QUERY_DIRECTORY 失败: 0x" + Integer.toHexString(resp.status));
                    }
                    ByteBuffer rb = ByteBuffer.wrap(resp.body).order(ByteOrder.LITTLE_ENDIAN);
                    int outOff = rb.getShort(2) & 0xffff;
                    int outLen = rb.getInt(4);
                    if (outLen <= 0 || outOff < HDR_LEN || outOff + outLen > resp.raw.length) break;

                    parseDirInfoBuffer(resp.raw, outOff, outLen, shareName, dirSmbPath, out);
                }
            } finally {
                closeFile(treeId, dir.fileId);
            }

            Collections.sort(out, (a, b) -> {
                if (a.directory != b.directory) return a.directory ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            });
            return out;
        }

        private static void parseDirInfoBuffer(byte[] raw, int off, int len, String shareName,
                                               String parentSmbPath, List<LanServerConfig.MediaItem> out) {
            int pos = off;
            int end = off + len;
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            while (pos + 104 <= end) {
                int nextOff = bb.getInt(pos);
                long eof = bb.getLong(pos + 40);
                int attrs = bb.getInt(pos + 56);
                int nameLen = bb.getInt(pos + 60);
                if (nameLen > 0 && pos + 104 + nameLen <= end) {
                    String name = new String(raw, pos + 104, nameLen, StandardCharsets.UTF_16LE);
                    if (!".".equals(name) && !"..".equals(name) && !name.startsWith("._")) {
                        boolean isDir = (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
                        String itemPath = parentSmbPath.isEmpty() ? name : (parentSmbPath + "/" + name);
                        out.add(new LanServerConfig.MediaItem(
                            name, itemPath, isDir, isDir ? -1L : eof, "", "", shareName));
                    }
                }
                if (nextOff <= 0) break;
                pos += nextOff;
            }
        }

        byte[] readFile(int treeId, byte[] fileId, long offset, int length) throws IOException {
            int creditCharge = Math.max(1, (length - 1) / 65536 + 1);
            ByteBuffer body = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 49);              // StructureSize
            body.put((byte) 0);                     // Padding
            body.put((byte) 0);                     // Flags
            body.putInt(length);                    // Length
            body.putLong(offset);                   // Offset
            body.put(fileId, 0, 16);                // FileId
            body.putInt(1);                         // MinimumCount
            body.putInt(0);                         // Channel
            body.putInt(0);                         // RemainingBytes
            body.putShort((short) 0);               // ReadChannelInfoOffset
            body.putShort((short) 0);               // ReadChannelInfoLength
            body.put((byte) 0);                     // 1-byte buffer pad

            SmbResponse resp = exchange(CMD_READ, treeId, body.array(), creditCharge, true);
            if (resp.status == STATUS_END_OF_FILE) return null;
            if (resp.status != STATUS_SUCCESS) {
                throw new IOException("SMB2 READ 失败 (offset=" + offset + "): 0x" + Integer.toHexString(resp.status));
            }
            ByteBuffer rb = ByteBuffer.wrap(resp.body).order(ByteOrder.LITTLE_ENDIAN);
            int dataOff = rb.get(2) & 0xff;
            int dataLen = rb.getInt(4);
            if (dataLen <= 0) return null;
            if (dataOff < HDR_LEN || dataOff + dataLen > resp.raw.length) {
                throw new IOException("SMB2 READ 数据偏移越界");
            }
            return Arrays.copyOfRange(resp.raw, dataOff, dataOff + dataLen);
        }

        // --- DCE/RPC srvsvc NetrShareEnum (Level 1) over SMB2 IOCTL ---

        private byte[] ioctlPipeTransceive(int treeId, byte[] fileId, byte[] input) throws IOException {
            ByteBuffer body = ByteBuffer.allocate(56 + input.length).order(ByteOrder.LITTLE_ENDIAN);
            body.putShort((short) 57);                  // StructureSize
            body.putShort((short) 0);                   // Reserved
            body.putInt(FSCTL_PIPE_TRANSCEIVE);         // CtlCode
            body.put(fileId, 0, 16);                    // FileId
            body.putInt(HDR_LEN + 56);                  // InputOffset
            body.putInt(input.length);                  // InputCount
            body.putInt(0);                             // MaxInputResponse
            body.putInt(0);                             // OutputOffset
            body.putInt(0);                             // OutputCount
            body.putInt(65536);                         // MaxOutputResponse
            body.putInt(0x00000001);                    // Flags: SMB2_0_IOCTL_IS_FSCTL
            body.putInt(0);                             // Reserved2
            body.put(input);

            SmbResponse resp = exchange(CMD_IOCTL, treeId, body.array(), 1, true);
            if (resp.status != STATUS_SUCCESS && resp.status != STATUS_BUFFER_OVERFLOW) {
                throw new IOException("SMB2 IOCTL srvsvc 失败: 0x" + Integer.toHexString(resp.status));
            }
            ByteBuffer rb = ByteBuffer.wrap(resp.body).order(ByteOrder.LITTLE_ENDIAN);
            int outOff = rb.getInt(32);
            int outLen = rb.getInt(36);
            if (outLen <= 0 || outOff < HDR_LEN || outOff + outLen > resp.raw.length) {
                throw new IOException("SMB2 IOCTL 响应为空");
            }
            return Arrays.copyOfRange(resp.raw, outOff, outOff + outLen);
        }

        void rpcBindSrvsvc(int treeId, byte[] fileId) throws IOException {
            // DCE/RPC Bind PDU for srvsvc {4b324fc8-1670-01d3-1278-5a47bf6ee188} v3.0 + NDR v2.0
            ByteBuffer p = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN);
            p.put((byte) 5).put((byte) 0);              // RPC 5.0
            p.put((byte) 11);                           // PDU type: BIND
            p.put((byte) 0x03);                         // Flags: FIRST | LAST
            p.putInt(0x00000010);                       // Data rep: little-endian ASCII IEEE
            p.putShort((short) 72);                     // Frag length
            p.putShort((short) 0);                      // Auth length
            p.putInt(1);                                // Call ID
            p.putShort((short) 4280);                   // Max Xmit Frag
            p.putShort((short) 4280);                   // Max Recv Frag
            p.putInt(0);                                // Assoc Group
            p.put((byte) 1).put((byte) 0).putShort((short) 0); // Num Ctx Items = 1
            p.putShort((short) 0);                      // Context ID = 0
            p.put((byte) 1).put((byte) 0);              // Num Trans Items = 1
            // Abstract syntax: srvsvc UUID
            p.putInt(0x4b324fc8).putShort((short) 0x1670).putShort((short) 0x01d3);
            p.put(new byte[] { 0x12, 0x78, 0x5a, 0x47, (byte) 0xbf, 0x6e, (byte) 0xe1, (byte) 0x88 });
            p.putShort((short) 3).putShort((short) 0);  // v3.0
            // Transfer syntax: NDR {8a885d04-1ceb-11c9-9fe8-08002b104860} v2.0
            p.putInt(0x8a885d04).putShort((short) 0x1ceb).putShort((short) 0x11c9);
            p.put(new byte[] { (byte) 0x9f, (byte) 0xe8, 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60 });
            p.putInt(2);                                // v2.0

            byte[] ack = ioctlPipeTransceive(treeId, fileId, p.array());
            if (ack.length < 16 || ack[2] != 12) {      // 12 = BIND_ACK
                throw new IOException("srvsvc RPC Bind 未获确认");
            }
        }

        List<String> rpcNetShareEnum(int treeId, byte[] fileId, String serverHost) throws IOException {
            // Build NDR stub for NetrShareEnum(serverName="\\host", infoStruct(level=1), preferMaxLen=-1, resume=0)
            String srv = "\\\\" + serverHost + "\0";
            byte[] srvU16 = srv.getBytes(StandardCharsets.UTF_16LE);
            int charCount = srv.length();
            int pad = (4 - (srvU16.length % 4)) % 4;

            ByteArrayOutputStream stub = new ByteArrayOutputStream();
            putLe32(stub, 0x00020000);       // Referent ID for ServerName
            putLe32(stub, charCount);        // MaxCount
            putLe32(stub, 0);                // Offset
            putLe32(stub, charCount);        // ActualCount
            stub.write(srvU16);
            for (int i = 0; i < pad; i++) stub.write(0);
            putLe32(stub, 1);                // InfoStruct.Level = 1
            putLe32(stub, 1);                // Union switch = 1
            putLe32(stub, 0x00020004);       // Referent ID for Level1 container
            putLe32(stub, 0);                // EntriesRead = 0
            putLe32(stub, 0);                // Buffer ptr = NULL
            putLe32(stub, 0xFFFFFFFF);       // PreferedMaximumLength = -1
            putLe32(stub, 0x00020008);       // ResumeHandle referent
            putLe32(stub, 0);                // ResumeHandle = 0

            byte[] stubBytes = stub.toByteArray();
            int totalLen = 24 + stubBytes.length;
            ByteBuffer req = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
            req.put((byte) 5).put((byte) 0); // RPC 5.0
            req.put((byte) 0);               // PDU type: REQUEST
            req.put((byte) 0x03);            // FIRST | LAST
            req.putInt(0x00000010);
            req.putShort((short) totalLen);
            req.putShort((short) 0);
            req.putInt(2);                   // Call ID
            req.putInt(stubBytes.length);    // Alloc hint
            req.putShort((short) 0);         // Context ID
            req.putShort((short) 15);        // Opnum 15 = NetrShareEnum
            req.put(stubBytes);

            byte[] respPdu = ioctlPipeTransceive(treeId, fileId, req.array());
            if (respPdu.length < 24 || respPdu[2] != 2) {
                throw new IOException("NetrShareEnum RPC 响应异常");
            }
            return parseNetShareEnumLevel1(respPdu, 24);
        }

        static List<String> parseNetShareEnumLevel1(byte[] buf, int off) throws IOException {
            // NDR response layout:
            //   [0] Level (4), [4] Switch (4), [8] ContainerPtr (4),
            //   [12] EntriesRead (4), [16] ArrayPtr (4),
            //   [20] MaxCount (4), then MaxCount * (NamePtr(4), Type(4), RemarkPtr(4)),
            //   followed by deferred conformant-varying UTF-16LE strings (Name, Remark) in order.
            if (buf.length < off + 24) return Collections.emptyList();
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            int entries = bb.getInt(off + 12);
            int arrayPtr = bb.getInt(off + 16);
            if (entries <= 0 || arrayPtr == 0) return Collections.emptyList();
            int pos = off + 20;
            int maxCount = bb.getInt(pos);
            pos += 4;
            int count = Math.min(entries, maxCount);
            if (count <= 0 || pos + count * 12 > buf.length) return Collections.emptyList();

            int[] namePtrs = new int[count];
            int[] types = new int[count];
            int[] remarkPtrs = new int[count];
            for (int i = 0; i < count; i++) {
                namePtrs[i] = bb.getInt(pos);
                types[i] = bb.getInt(pos + 4);
                remarkPtrs[i] = bb.getInt(pos + 8);
                pos += 12;
            }

            List<String> diskShares = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String name = "";
                if (namePtrs[i] != 0) {
                    int[] nextPos = { pos };
                    name = readNdrUnicodeString(buf, nextPos);
                    pos = nextPos[0];
                }
                if (remarkPtrs[i] != 0) {
                    int[] nextPos = { pos };
                    readNdrUnicodeString(buf, nextPos);
                    pos = nextPos[0];
                }
                // Share type low byte 0 = STYPE_DISKTREE; skip hidden/admin shares ending with '$'
                int baseType = types[i] & 0x0FFFFFFF;
                if (baseType == 0 && !name.isEmpty() && !name.endsWith("$")) {
                    diskShares.add(name);
                }
            }
            return diskShares;
        }

        private static String readNdrUnicodeString(byte[] buf, int[] posRef) {
            int pos = (posRef[0] + 3) & ~3;
            if (pos + 12 > buf.length) { posRef[0] = buf.length; return ""; }
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            int actualCount = bb.getInt(pos + 8);
            pos += 12;
            int byteLen = actualCount * 2;
            if (actualCount <= 0 || pos + byteLen > buf.length) {
                posRef[0] = Math.min(buf.length, pos);
                return "";
            }
            String s = new String(buf, pos, byteLen, StandardCharsets.UTF_16LE);
            if (s.endsWith("\0")) s = s.substring(0, s.length() - 1);
            posRef[0] = (pos + byteLen + 3) & ~3;
            return s;
        }

        // --- Low-level NetBIOS framing + SMB2 header + optional signing ---

        private SmbResponse exchange(short cmd, int treeId, byte[] body, int creditCharge, boolean allowSign)
                throws IOException {
            long msgId = nextMsgId;
            nextMsgId += Math.max(1, creditCharge);

            byte[] pdu = new byte[HDR_LEN + body.length];
            ByteBuffer hb = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN);
            hb.putInt(0, SMB2_MAGIC);
            hb.putShort(4, (short) HDR_LEN);
            hb.putShort(6, (short) Math.max(1, creditCharge));
            hb.putShort(12, cmd);
            hb.putShort(14, (short) Math.max(32, creditCharge * 4)); // CreditRequest
            boolean sign = allowSign && signingRequired && signingKey != null;
            hb.putInt(16, sign ? FLAGS_SIGNED : 0);
            hb.putLong(24, msgId);
            hb.putInt(36, treeId);
            hb.putLong(40, sessionId);
            System.arraycopy(body, 0, pdu, HDR_LEN, body.length);

            if (sign) {
                byte[] sig = computeSignature(dialect, signingKey, pdu);
                System.arraycopy(sig, 0, pdu, 48, 16);
            }

            // Write 4-byte NetBIOS Session Service framing header (big-endian 24-bit length)
            int len = pdu.length;
            out.write(0);
            out.write((len >>> 16) & 0xff);
            out.write((len >>> 8) & 0xff);
            out.write(len & 0xff);
            out.write(pdu);
            out.flush();

            // Read response (skipping STATUS_PENDING interim async responses if any)
            while (true) {
                byte[] nbHdr = new byte[4];
                readFully(in, nbHdr, 0, 4);
                int respLen = ((nbHdr[1] & 0xff) << 16) | ((nbHdr[2] & 0xff) << 8) | (nbHdr[3] & 0xff);
                if (respLen < HDR_LEN || respLen > 8 * 1024 * 1024) {
                    throw new IOException("SMB2 响应包大小异常: " + respLen);
                }
                byte[] raw = new byte[respLen];
                readFully(in, raw, 0, respLen);
                SmbResponse resp = new SmbResponse(raw);
                if (resp.status == 0x00000103) continue; // STATUS_PENDING
                return resp;
            }
        }

        @Override public void close() {
            try {
                if (sessionId != 0 && !sock.isClosed()) {
                    ByteBuffer body = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
                    body.putShort((short) 4);
                    body.putShort((short) 0);
                    exchange(CMD_LOGOFF, 0, body.array(), 1, true);
                }
            } catch (Throwable ignored) {}
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    // =========================================================================
    // Crypto Helpers: NTLMv2 (MD4 + HMAC-MD5), SPNEGO DER, SMB2/3 Signing
    // =========================================================================

    static final class NtlmV2 {
        private static final byte[] SIG = { 'N', 'T', 'L', 'M', 'S', 'S', 'P', 0 };

        static final class Challenge {
            final byte[] serverChallenge;
            final byte[] targetInfo;
            Challenge(byte[] sc, byte[] ti) { this.serverChallenge = sc; this.targetInfo = ti; }
        }

        static final class AuthResult {
            final byte[] type3;
            final byte[] sessionBaseKey;
            AuthResult(byte[] t3, byte[] key) { this.type3 = t3; this.sessionBaseKey = key; }
        }

        static byte[] buildType1() {
            int flags = 0x00000001 // UNICODE
                      | 0x00000004 // REQUEST_TARGET
                      | 0x00000010 // SIGN
                      | 0x00000200 // NTLM
                      | 0x00080000 // EXTENDED_SESSIONSECURITY
                      | 0x20000000 // 128
                      | 0x80000000;// 56
            ByteBuffer bb = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            bb.put(SIG);
            bb.putInt(1);     // Type 1
            bb.putInt(flags);
            bb.putLong(0L);   // DomainNameFields (empty)
            bb.putLong(0L);   // WorkstationFields (empty)
            return bb.array();
        }

        static Challenge parseChallenge(byte[] secBuf) throws IOException {
            int idx = indexOfBytes(secBuf, SIG);
            if (idx < 0 || idx + 48 > secBuf.length) {
                throw new IOException("服务器未返回 NTLMSSP Challenge");
            }
            ByteBuffer bb = ByteBuffer.wrap(secBuf, idx, secBuf.length - idx).slice().order(ByteOrder.LITTLE_ENDIAN);
            int msgType = bb.getInt(8);
            if (msgType != 2) throw new IOException("非 NTLM Type 2 挑战消息: " + msgType);
            byte[] serverChal = Arrays.copyOfRange(secBuf, idx + 24, idx + 32);
            int tiLen = bb.getShort(40) & 0xffff;
            int tiOff = bb.getInt(44);
            byte[] targetInfo = new byte[0];
            if (tiLen > 0 && tiOff >= 0 && idx + tiOff + tiLen <= secBuf.length) {
                targetInfo = Arrays.copyOfRange(secBuf, idx + tiOff, idx + tiOff + tiLen);
            }
            return new Challenge(serverChal, targetInfo);
        }

        static AuthResult buildType3(Challenge chal, String domain, String user, String pass, boolean anon)
                throws IOException {
            int flags = 0x00000001 | 0x00000010 | 0x00000200 | 0x00080000 | 0x20000000 | 0x80000000;
            byte[] lmResp;
            byte[] ntResp;
            byte[] sessionBaseKey = null;
            byte[] domainBytes = domain.getBytes(StandardCharsets.UTF_16LE);
            byte[] userBytes = user.getBytes(StandardCharsets.UTF_16LE);
            byte[] wsBytes = "PULSAR".getBytes(StandardCharsets.UTF_16LE);

            if (anon) {
                flags |= 0x00000800; // ANONYMOUS
                lmResp = new byte[0];
                ntResp = new byte[0];
                domainBytes = new byte[0];
                userBytes = new byte[0];
            } else {
                byte[] ntHash = md4(pass.getBytes(StandardCharsets.UTF_16LE));
                byte[] userDom = (user.toUpperCase(Locale.ROOT) + domain).getBytes(StandardCharsets.UTF_16LE);
                byte[] ntlmV2Hash = hmacMd5(ntHash, userDom);

                byte[] clientChal = new byte[8];
                new SecureRandom().nextBytes(clientChal);

                // Extract server FILETIME if present in TargetInfo, else compute current FILETIME
                long filetime = findTimestampInTargetInfo(chal.targetInfo);
                if (filetime == 0L) {
                    filetime = (System.currentTimeMillis() + 11644473600000L) * 10000L;
                }

                // Temp blob = 0x01, 0x01, 6 zero bytes, FILETIME(8), clientChal(8), 4 zero bytes, targetInfo, 4 zero bytes
                ByteBuffer temp = ByteBuffer.allocate(28 + chal.targetInfo.length + 4).order(ByteOrder.LITTLE_ENDIAN);
                temp.put((byte) 1).put((byte) 1);
                temp.putShort((short) 0).putInt(0);
                temp.putLong(filetime);
                temp.put(clientChal);
                temp.putInt(0);
                temp.put(chal.targetInfo);
                temp.putInt(0);
                byte[] tempBytes = temp.array();

                byte[] proofInput = new byte[8 + tempBytes.length];
                System.arraycopy(chal.serverChallenge, 0, proofInput, 0, 8);
                System.arraycopy(tempBytes, 0, proofInput, 8, tempBytes.length);
                byte[] ntProofStr = hmacMd5(ntlmV2Hash, proofInput);

                ntResp = new byte[16 + tempBytes.length];
                System.arraycopy(ntProofStr, 0, ntResp, 0, 16);
                System.arraycopy(tempBytes, 0, ntResp, 16, tempBytes.length);
                lmResp = new byte[24]; // zeroed LMv2 when NTLMv2 + TargetInfo is used
                sessionBaseKey = hmacMd5(ntlmV2Hash, ntProofStr);
            }

            int off = 72;
            int domOff = off; off += domainBytes.length;
            int usrOff = off; off += userBytes.length;
            int wsOff  = off; off += wsBytes.length;
            int lmOff  = off; off += lmResp.length;
            int ntOff  = off; off += ntResp.length;
            int skOff  = off;

            ByteBuffer bb = ByteBuffer.allocate(off).order(ByteOrder.LITTLE_ENDIAN);
            bb.put(SIG);
            bb.putInt(3); // Type 3
            putSecBufDesc(bb, lmResp.length, lmOff);
            putSecBufDesc(bb, ntResp.length, ntOff);
            putSecBufDesc(bb, domainBytes.length, domOff);
            putSecBufDesc(bb, userBytes.length, usrOff);
            putSecBufDesc(bb, wsBytes.length, wsOff);
            putSecBufDesc(bb, 0, skOff); // EncryptedRandomSessionKey (empty)
            bb.putInt(flags);
            bb.putLong(0L); // Version (unused)
            bb.put(domainBytes);
            bb.put(userBytes);
            bb.put(wsBytes);
            bb.put(lmResp);
            bb.put(ntResp);
            return new AuthResult(bb.array(), sessionBaseKey);
        }

        private static void putSecBufDesc(ByteBuffer bb, int len, int offset) {
            bb.putShort((short) len);
            bb.putShort((short) len);
            bb.putInt(offset);
        }

        private static long findTimestampInTargetInfo(byte[] ti) {
            if (ti == null || ti.length < 4) return 0L;
            ByteBuffer bb = ByteBuffer.wrap(ti).order(ByteOrder.LITTLE_ENDIAN);
            int p = 0;
            while (p + 4 <= ti.length) {
                int avId = bb.getShort(p) & 0xffff;
                int avLen = bb.getShort(p + 2) & 0xffff;
                p += 4;
                if (avId == 0) break;
                if (avId == 7 && avLen == 8 && p + 8 <= ti.length) {
                    return bb.getLong(p);
                }
                p += avLen;
            }
            return 0L;
        }
    }

    private static byte[] wrapSpnegoInit(byte[] mechToken) {
        byte[] mechTypes = derTag(0xA0, derTag(0x30, NTLMSSP_OID));
        byte[] tok = derTag(0xA2, derTag(0x04, mechToken));
        byte[] negInit = derTag(0xA0, derTag(0x30, concat(mechTypes, tok)));
        return derTag(0x60, concat(SPNEGO_OID, negInit));
    }

    private static byte[] wrapSpnegoResp(byte[] responseToken) {
        byte[] tok = derTag(0xA2, derTag(0x04, responseToken));
        return derTag(0xA1, derTag(0x30, tok));
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 5);
        out.write(tag);
        int len = content.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write((len >>> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.write(content, 0, len);
        return out.toByteArray();
    }

    private static byte[] deriveSigningKey(int dialect, byte[] sessionKey) throws IOException {
        if (dialect < 0x0300) return sessionKey;
        // SMB 3.0 / 3.0.2 SP800-108 KDF in Counter Mode with HMAC-SHA256:
        // KDF(Ki, Label="SMB2AESCMAC\0", Context="SmbSign\0", L=128)
        byte[] label = "SMB2AESCMAC\0".getBytes(StandardCharsets.US_ASCII);
        byte[] context = "SmbSign\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer input = ByteBuffer.allocate(4 + label.length + 1 + context.length + 4).order(ByteOrder.BIG_ENDIAN);
        input.putInt(1);
        input.put(label);
        input.put((byte) 0);
        input.put(context);
        input.putInt(128);
        byte[] derived = hmacSha256(sessionKey, input.array());
        return Arrays.copyOf(derived, 16);
    }

    private static byte[] computeSignature(int dialect, byte[] key, byte[] pdu) throws IOException {
        if (dialect < 0x0300) {
            return Arrays.copyOf(hmacSha256(key, pdu), 16);
        }
        return aes128Cmac(key, pdu);
    }

    private static byte[] hmacMd5(byte[] key, byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacMD5");
            mac.init(new SecretKeySpec(key, "HmacMD5"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IOException("HmacMD5 失败", e);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IOException("HmacSHA256 失败", e);
        }
    }

    /** RFC 4493 AES-128-CMAC for SMB 3.0 / 3.0.2 packet signing. */
    static byte[] aes128Cmac(byte[] key, byte[] msg) throws IOException {
        try {
            Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] L = aes.doFinal(new byte[16]);
            byte[] k1 = cmacShift(L);
            byte[] k2 = cmacShift(k1);

            int n = (msg.length + 15) / 16;
            boolean complete;
            if (n == 0) {
                n = 1;
                complete = false;
            } else {
                complete = (msg.length % 16) == 0;
            }

            byte[] last = new byte[16];
            int lastOff = (n - 1) * 16;
            if (complete) {
                for (int i = 0; i < 16; i++) last[i] = (byte) (msg[lastOff + i] ^ k1[i]);
            } else {
                int rem = msg.length - lastOff;
                System.arraycopy(msg, lastOff, last, 0, rem);
                last[rem] = (byte) 0x80;
                for (int i = 0; i < 16; i++) last[i] ^= k2[i];
            }

            byte[] x = new byte[16];
            byte[] y = new byte[16];
            for (int blk = 0; blk < n - 1; blk++) {
                int off = blk * 16;
                for (int i = 0; i < 16; i++) y[i] = (byte) (x[i] ^ msg[off + i]);
                x = aes.doFinal(y);
            }
            for (int i = 0; i < 16; i++) y[i] = (byte) (x[i] ^ last[i]);
            return aes.doFinal(y);
        } catch (Exception e) {
            throw new IOException("AES-CMAC 签名失败", e);
        }
    }

    private static byte[] cmacShift(byte[] in) {
        byte[] out = new byte[16];
        int carry = 0;
        for (int i = 15; i >= 0; i--) {
            int v = in[i] & 0xff;
            out[i] = (byte) ((v << 1) | carry);
            carry = (v >>> 7) & 1;
        }
        if ((in[0] & 0x80) != 0) out[15] ^= (byte) 0x87;
        return out;
    }

    /** RFC 1320 MD4 (for NTLM NT password hash). */
    static byte[] md4(byte[] input) {
        int len = input.length;
        int paddedLen = ((len + 8) / 64 + 1) * 64;
        byte[] msg = new byte[paddedLen];
        System.arraycopy(input, 0, msg, 0, len);
        msg[len] = (byte) 0x80;
        long bitLen = (long) len * 8L;
        for (int i = 0; i < 8; i++) msg[paddedLen - 8 + i] = (byte) ((bitLen >>> (8 * i)) & 0xff);

        int a = 0x67452301, b = 0xEFCDAB89, c = 0x98BADCFE, d = 0x10325476;
        int[] x = new int[16];
        ByteBuffer bb = ByteBuffer.wrap(msg).order(ByteOrder.LITTLE_ENDIAN);
        for (int off = 0; off < paddedLen; off += 64) {
            for (int i = 0; i < 16; i++) x[i] = bb.getInt(off + i * 4);
            int aa = a, bb2 = b, cc = c, dd = d;

            int[] s1 = { 3, 7, 11, 19 };
            for (int i = 0; i < 16; i++) {
                int f = (b & c) | ((~b) & d);
                int t = Integer.rotateLeft(a + f + x[i], s1[i & 3]);
                a = d; d = c; c = b; b = t;
            }
            int[] idx2 = { 0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15 };
            int[] s2 = { 3, 5, 9, 13 };
            for (int i = 0; i < 16; i++) {
                int g = (b & c) | (b & d) | (c & d);
                int t = Integer.rotateLeft(a + g + x[idx2[i]] + 0x5A827999, s2[i & 3]);
                a = d; d = c; c = b; b = t;
            }
            int[] idx3 = { 0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15 };
            int[] s3 = { 3, 9, 11, 15 };
            for (int i = 0; i < 16; i++) {
                int h = b ^ c ^ d;
                int t = Integer.rotateLeft(a + h + x[idx3[i]] + 0x6ED9EBA1, s3[i & 3]);
                a = d; d = c; c = b; b = t;
            }
            a += aa; b += bb2; c += cc; d += dd;
        }
        ByteBuffer out = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(a).putInt(b).putInt(c).putInt(d);
        return out.array();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static void putLe32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 24) & 0xff);
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int rem = len;
        while (rem > 0) {
            int n = in.read(buf, off, rem);
            if (n < 0) throw new EOFException("SMB2 连接意外关闭");
            off += n;
            rem -= n;
        }
    }

    private static String trimSlashes(String s) {
        if (s == null) return "";
        String r = s.trim().replace('\\', '/');
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    private static String toSmbPath(String p) {
        return trimSlashes(p).replace('/', '\\');
    }
}
