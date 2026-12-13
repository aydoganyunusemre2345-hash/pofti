package com.pofti.app;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

/** Android TV Remote v2: pairing 6467, remote 6466. */
public class PoftiTv {
  // Yeni alias, önceki yalnızca RSA-PKCS1 destekli anahtarın TLS 1.3'ü engellemesini önler.
  private static final String ALIAS = "pofti_tv_v3";
  private static final ExecutorService EX = Executors.newCachedThreadPool();
  private static SSLSocket pairSock, remSock;
  private static OutputStream pout, rout;
  private static String remIp = "";
  private static volatile boolean ready = false;

  private static void varint(ByteArrayOutputStream o, long v) {
    while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
    o.write((int) v);
  }
  private static byte[] fVar(int f, long v) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(); varint(o, f << 3); varint(o, v); return o.toByteArray();
  }
  private static byte[] fBytes(int f, byte[] b) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(); varint(o, (f << 3) | 2); varint(o, b.length); o.write(b, 0, b.length); return o.toByteArray();
  }
  private static byte[] fStr(int f, String s) { return fBytes(f, s.getBytes(StandardCharsets.UTF_8)); }
  private static byte[] cat(byte[]... p) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(); for (byte[] x : p) o.write(x, 0, x.length); return o.toByteArray();
  }
  private static byte[] pm(byte[] inner) { return cat(fVar(1, 2), fVar(2, 200), inner); }

  private static long[] rv(byte[] b, int i) throws IOException {
    long r = 0; int s = 0;
    while (i < b.length && s < 64) {
      int x = b[i++] & 0xff; r |= (long) (x & 0x7f) << s;
      if ((x & 0x80) == 0) return new long[] { r, i };
      s += 7;
    }
    throw new IOException("Geçersiz protobuf varint.");
  }
  private static Map<Integer, Object> parse(byte[] b) throws IOException {
    Map<Integer, Object> m = new HashMap<>(); int i = 0;
    while (i < b.length) {
      long[] t = rv(b, i); int tag = (int) t[0]; i = (int) t[1];
      int f = tag >>> 3, w = tag & 7;
      if (f == 0) throw new IOException("Geçersiz protobuf alanı.");
      if (w == 0) { long[] v = rv(b, i); m.put(f, v[0]); i = (int) v[1]; }
      else if (w == 2) {
        long[] l = rv(b, i); long size = l[0]; i = (int) l[1];
        if (size < 0 || size > b.length - i) throw new IOException("Geçersiz protobuf uzunluğu.");
        int len = (int) size; m.put(f, Arrays.copyOfRange(b, i, i + len)); i += len;
      } else if (w == 5) { if (i + 4 > b.length) throw new IOException("Eksik protobuf verisi."); i += 4; }
      else if (w == 1) { if (i + 8 > b.length) throw new IOException("Eksik protobuf verisi."); i += 8; }
      else throw new IOException("Desteklenmeyen protobuf alanı.");
    }
    return m;
  }
  private static void sendRaw(OutputStream o, byte[] m) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream(); varint(b, m.length); b.write(m, 0, m.length);
    synchronized (o) { o.write(b.toByteArray()); o.flush(); }
  }
  private static byte[] read(InputStream in) throws IOException {
    long len = 0; int shift = 0;
    while (true) {
      int v = in.read(); if (v < 0) throw new EOFException("TV bağlantıyı kapattı.");
      len |= (long) (v & 0x7f) << shift;
      if ((v & 0x80) == 0) break;
      shift += 7; if (shift >= 64) throw new IOException("Geçersiz mesaj uzunluğu.");
    }
    if (len < 0 || len > 1024 * 1024) throw new IOException("TV'den geçersiz mesaj uzunluğu geldi.");
    byte[] d = new byte[(int) len]; int n = 0;
    while (n < d.length) { int r = in.read(d, n, d.length - n); if (r < 0) throw new EOFException("TV mesajı tamamlanmadı."); n += r; }
    return d;
  }

  private static KeyStore ks() throws Exception { KeyStore k = KeyStore.getInstance("AndroidKeyStore"); k.load(null); return k; }

  private static void ensureKey() throws Exception {
    KeyStore store = ks();
    if (store.containsAlias(ALIAS) && store.getCertificate(ALIAS) != null) return;
    KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
    KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
      .setKeySize(2048)
      .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
      .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
      .setCertificateSubject(new X500Principal("CN=Pofti Android TV Remote v3"))
      .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
      .setCertificateNotBefore(new Date(System.currentTimeMillis() - 86400000L))
      .setCertificateNotAfter(new Date(System.currentTimeMillis() + 10L * 365L * 86400000L))
      .build();
    g.initialize(spec); g.generateKeyPair();
  }

  private static SSLSocket connect(String host, int port) throws Exception {
    if (host == null || host.trim().isEmpty()) throw new IOException("TV IP adresi boş.");
    ensureKey();
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks(), null);
    TrustManager[] tm = new TrustManager[] { new X509TrustManager() {
      @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
      @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
      @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }};
    // TLS sürümünü sabitleme: Android'in desteklediği TLS 1.3/1.2 sürümlerini kullan.
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(kmf.getKeyManagers(), tm, null);
    SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
    List<String> enabled = new ArrayList<>();
    for (String p : socket.getSupportedProtocols()) if ("TLSv1.3".equals(p) || "TLSv1.2".equals(p)) enabled.add(p);
    if (!enabled.isEmpty()) socket.setEnabledProtocols(enabled.toArray(new String[0]));
    socket.setSoTimeout(20000);
    socket.connect(new InetSocketAddress(host.trim(), port), 8000);
    socket.setUseClientMode(true);
    socket.startHandshake();
    return socket;
  }

  private static void closePair() {
    try { if (pairSock != null) pairSock.close(); } catch (Exception ignored) {}
    pairSock = null; pout = null;
  }

  /** Boş dönerse eşleştirme yapılandırması tamamlandı ve TV kod göstermelidir. */
  public static String eslestir(String host) {
    try {
      closePair();
      SSLSocket s = connect(host, 6467); pairSock = s;
      InputStream in = s.getInputStream(); pout = s.getOutputStream();
      byte[] request = fBytes(10, cat(fStr(1, "androidtv-remote"), fStr(2, "Pofti")));
      sendRaw(pout, pm(request));
      while (true) {
        Map<Integer, Object> p = parse(read(in));
        Object status = p.get(2);
        if (status instanceof Long && ((Long) status) != 200L) return "TV eşleştirmeyi reddetti (durum " + status + ").";
        if (p.containsKey(11)) {
          // Options: input_encodings=HEX/6, output_encodings=HEX/6, preferred_role=INPUT.
          byte[] hex6 = cat(fVar(1, 3), fVar(2, 6));
          byte[] options = cat(fBytes(1, hex6), fBytes(2, hex6), fVar(3, 1));
          sendRaw(pout, pm(fBytes(20, options)));
        } else if (p.containsKey(20)) {
          // Configuration: encoding=HEX/6, client_role=INPUT.
          byte[] config = cat(fBytes(1, cat(fVar(1, 3), fVar(2, 6))), fVar(2, 1));
          sendRaw(pout, pm(fBytes(30, config)));
        } else if (p.containsKey(31)) {
          return "";
        }
      }
    } catch (Exception e) {
      closePair();
      return "Eşleştirme bağlantısı: " + e.getClass().getSimpleName() + ": " + e.getMessage();
    }
  }

  private static byte[] un(BigInteger v) {
    byte[] b = v.toByteArray(); return (b.length > 1 && b[0] == 0) ? Arrays.copyOfRange(b, 1, b.length) : b;
  }
  public static String kod(String code) {
    try {
      if (pairSock == null || pairSock.isClosed() || pout == null) return "Önce eşleştirmeyi başlat.";
      code = code.trim().toUpperCase();
      if (!code.matches("[0-9A-F]{6}")) return "Kod 6 karakter olmalı (0-9 ve A-F).";
      byte[] cb = new byte[3];
      for (int i = 0; i < 3; i++) cb[i] = (byte) Integer.parseInt(code.substring(2 * i, 2 * i + 2), 16);
      Certificate[] sc = pairSock.getSession().getPeerCertificates();
      RSAPublicKey sp = (RSAPublicKey) sc[0].getPublicKey();
      RSAPublicKey cp = (RSAPublicKey) ks().getCertificate(ALIAS).getPublicKey();
      MessageDigest d = MessageDigest.getInstance("SHA-256");
      d.update(un(cp.getModulus())); d.update(un(cp.getPublicExponent()));
      d.update(un(sp.getModulus())); d.update(un(sp.getPublicExponent()));
      d.update(cb, 1, 2);
      byte[] h = d.digest();
      if (h[0] != cb[0]) return "Kod kontrolü başarısız; TV'deki kodu tekrar kontrol et.";
      sendRaw(pout, pm(fBytes(40, fBytes(1, h))));
      InputStream in = pairSock.getInputStream();
      while (true) {
        Map<Integer, Object> p = parse(read(in)); Object status = p.get(2);
        if (status instanceof Long && ((Long) status) != 200L) return "TV kodu kabul etmedi (durum " + status + ").";
        if (p.containsKey(41)) { closePair(); return ""; }
      }
    } catch (Exception e) { closePair(); return "Kod gönderilemedi: " + e.getClass().getSimpleName() + ": " + e.getMessage(); }
  }

  private static void closeRem() {
    ready = false; try { if (remSock != null) remSock.close(); } catch (Exception ignored) {}
    remSock = null; rout = null; remIp = "";
  }
  private static synchronized String baglan(String host) {
    if (remSock != null && !remSock.isClosed() && host.equals(remIp)) return "";
    closeRem();
    try {
      final SSLSocket s = connect(host, 6466);
      remSock = s; rout = s.getOutputStream(); remIp = host; ready = false;
      EX.execute(() -> loop(s));
      for (int i = 0; i < 30 && !ready; i++) Thread.sleep(100);
      return "";
    } catch (Exception e) { closeRem(); return "Bağlanamadı: " + e.getClass().getSimpleName() + ": " + e.getMessage(); }
  }
  private static void loop(SSLSocket s) {
    try {
      InputStream in = s.getInputStream();
      while (true) {
        Map<Integer, Object> p = parse(read(in)); OutputStream o = rout;
        if (o == null) return;
        if (p.containsKey(1)) {
          sendRaw(o, fBytes(1, cat(fVar(1, 622), fBytes(2, cat(fStr(1, "Pofti"), fStr(2, "Pofti"), fVar(3, 1), fStr(4, "1"), fStr(5, "androidtv-remote"), fStr(6, "1.0.0"))))));
        } else if (p.containsKey(2)) {
          sendRaw(o, fBytes(2, fVar(1, 622)));
        } else if (p.containsKey(8)) {
          long v = 0; Object a = p.get(8);
          if (a instanceof byte[]) { Object x = parse((byte[]) a).get(1); if (x instanceof Long) v = (Long) x; }
          sendRaw(o, fBytes(9, fVar(1, v)));
        } else if (p.containsKey(40)) ready = true;
      }
    } catch (Exception e) { closeRem(); }
  }
  public static String tus(String host, int key) {
    String e = baglan(host); if (!e.isEmpty()) return e;
    try { sendRaw(rout, fBytes(10, cat(fVar(1, key), fVar(2, 3)))); return ""; }
    catch (Exception x) { closeRem(); return "Gönderilemedi: " + x.getClass().getSimpleName() + ": " + x.getMessage(); }
  }
  public static String link(String host, String url) {
    String e = baglan(host); if (!e.isEmpty()) return e;
    try { sendRaw(rout, fBytes(90, fStr(1, url))); return ""; }
    catch (Exception x) { closeRem(); return "Gönderilemedi: " + x.getClass().getSimpleName() + ": " + x.getMessage(); }
  }

  public static List<String[]> bul(Context c, long ms) {
    final List<String[]> out = Collections.synchronizedList(new ArrayList<String[]>());
    final NsdManager nm = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
    NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
      public void onDiscoveryStarted(String t) {}
      public void onDiscoveryStopped(String t) {}
      public void onStartDiscoveryFailed(String t, int e) {}
      public void onStopDiscoveryFailed(String t, int e) {}
      public void onServiceLost(NsdServiceInfo s) {}
      public void onServiceFound(NsdServiceInfo s) {
        nm.resolveService(s, new NsdManager.ResolveListener() {
          public void onResolveFailed(NsdServiceInfo i, int e) {}
          public void onServiceResolved(NsdServiceInfo i) {
            if (i.getHost() != null) out.add(new String[] { i.getServiceName(), i.getHost().getHostAddress() });
          }
        });
      }
    };
    try { nm.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, dl); Thread.sleep(ms); nm.stopServiceDiscovery(dl); }
    catch (Exception ignored) {}
    return new ArrayList<>(out);
  }
}
