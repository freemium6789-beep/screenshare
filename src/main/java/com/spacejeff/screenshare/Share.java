package com.spacejeff.screenshare;
import android.app.*; import android.content.*; import android.os.*; import android.util.*;
import android.media.projection.MediaProjection;
import org.webrtc.*;
import java.io.*; import java.net.*; import java.util.*; import java.util.concurrent.*;

public class Share extends Service {
  static final String KEY = "spacejeff", MDNS = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\\.local";
  static class Offer { String id = UUID.randomUUID().toString(), src, sdp, ip; BlockingQueue<String> answer = new ArrayBlockingQueue<>(1); }
  final ExecutorService pool = Executors.newCachedThreadPool();
  final LinkedBlockingQueue<Offer> pending = new LinkedBlockingQueue<>();
  final Map<String,Offer> waiting = new ConcurrentHashMap<>();
  final Map<String,String> ready = new ConcurrentHashMap<>();
  final Set<PeerConnection> peers = ConcurrentHashMap.newKeySet();
  volatile boolean running; int mode; String pin, relay;
  ServerSocket server; PeerConnectionFactory factory; EglBase egl; VideoCapturer capturer; VideoTrack track;

  public IBinder onBind(Intent i) { return null; }

  public int onStartCommand(Intent i, int flags, int id) {
    if (i == null || running) return START_NOT_STICKY;
    mode = i.getIntExtra("mode", 0); pin = i.getStringExtra("pin"); relay = i.getStringExtra("relay");
    getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("s", "Sharing", 2));
    Notification n = new Notification.Builder(this, "s").setContentTitle("SpaceJeff is running")
      .setSmallIcon(android.R.drawable.ic_menu_share).build();
    if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, mode == 1 ? 16 : 32); // connectedDevice : mediaProjection
    else startForeground(1, n);
    running = true;
    try {
      if (mode != 1) capture(i.getParcelableExtra("projection"));
      if (mode != 2) { server = new ServerSocket(8080); pool.execute(this::accept); }
      else pool.execute(this::present);
    } catch (Exception e) { Log.e("ss", "start", e); stopSelf(); }
    return START_NOT_STICKY;
  }

  int[] size() {
    DisplayMetrics m = new DisplayMetrics();
    getSystemService(android.hardware.display.DisplayManager.class).getDisplay(0).getRealMetrics(m);
    float k = Math.min(1f, 1920f / Math.max(m.widthPixels, m.heightPixels));
    return new int[]{(int)(m.widthPixels * k) & ~1, (int)(m.heightPixels * k) & ~1};
  }

  void capture(Intent projection) {
    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
    egl = EglBase.create();
    PeerConnectionFactory.Options o = new PeerConnectionFactory.Options();
    o.disableNetworkMonitor = true; // so hotspot interfaces are used too
    factory = PeerConnectionFactory.builder().setOptions(o)
      .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
      .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
    capturer = new ScreenCapturerAndroid(projection, new MediaProjection.Callback() { public void onStop() { stopSelf(); } });
    VideoSource source = factory.createVideoSource(true);
    capturer.initialize(SurfaceTextureHelper.create("cap", egl.getEglBaseContext()), this, source.getCapturerObserver());
    int[] s = size(); capturer.startCapture(s[0], s[1], 30);
    track = factory.createVideoTrack("screen", source);
  }

  public void onConfigurationChanged(android.content.res.Configuration c) {
    if (capturer != null) { int[] s = size(); capturer.changeCaptureFormat(s[0], s[1], 30); }
  }

  // Answers one viewer's WebRTC offer with this phone's screen.
  String answer(String offer) throws Exception {
    CountDownLatch ice = new CountDownLatch(1), done = new CountDownLatch(1);
    PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(new ArrayList<>());
    cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
    PeerConnection[] ref = new PeerConnection[1];
    PeerConnection pc = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
      public void onIceGatheringChange(PeerConnection.IceGatheringState s) { if (s == PeerConnection.IceGatheringState.COMPLETE) ice.countDown(); }
      public void onConnectionChange(PeerConnection.PeerConnectionState s) {
        if (s == PeerConnection.PeerConnectionState.FAILED || s == PeerConnection.PeerConnectionState.DISCONNECTED)
          pool.execute(() -> { if (peers.remove(ref[0])) ref[0].dispose(); });
      }
      public void onSignalingChange(PeerConnection.SignalingState s) {}
      public void onIceConnectionChange(PeerConnection.IceConnectionState s) {}
      public void onIceConnectionReceivingChange(boolean b) {}
      public void onIceCandidate(IceCandidate c) {}
      public void onIceCandidatesRemoved(IceCandidate[] c) {}
      public void onAddStream(MediaStream m) {}
      public void onRemoveStream(MediaStream m) {}
      public void onDataChannel(DataChannel d) {}
      public void onRenegotiationNeeded() {}
    });
    ref[0] = pc; peers.add(pc);
    SessionDescription[] made = new SessionDescription[1];
    SdpObserver o = new SdpObserver() {
      public void onCreateSuccess(SessionDescription d) { made[0] = d; pc.setLocalDescription(this, d); }
      public void onSetSuccess() { if (made[0] == null) pc.createAnswer(this, new MediaConstraints()); else done.countDown(); }
      public void onCreateFailure(String e) { Log.e("ss", e); done.countDown(); }
      public void onSetFailure(String e) { Log.e("ss", e); done.countDown(); }
    };
    pc.addTrack(track, Collections.singletonList("screen"));
    pc.setRemoteDescription(o, new SessionDescription(SessionDescription.Type.OFFER, offer));
    done.await(10, TimeUnit.SECONDS);
    ice.await(2500, TimeUnit.MILLISECONDS);
    return pc.getLocalDescription().description;
  }

  // Mode 3: poll the relay for viewers, the same way the Windows host page does.
  void present() {
    String base = "http://" + relay + "/api/", key = "key=" + KEY;
    long announced = 0;
    while (running) try {
      if (System.currentTimeMillis() - announced > 20000) { http(base + "ready?" + key + "&src=screen&on=1&label=Phone", ""); announced = System.currentTimeMillis(); }
      String t = http(base + "poll?" + key, null);
      if (t.isEmpty()) continue;
      String[] p = t.split("\n", 3);
      http(base + "answer?" + key + "&id=" + p[0], answer(p[2]));
      http(base + "count?" + key + "&n=" + peers.size(), "");
    } catch (Exception e) { Log.e("ss", "relay", e); SystemClock.sleep(2000); announced = 0; }
  }

  static String http(String url, String body) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(5000); c.setReadTimeout(32000);
    if (body != null) { c.setRequestMethod("POST"); c.setDoOutput(true); try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes("UTF-8")); } }
    try (InputStream in = c.getInputStream()) { return text(in); }
  }
  static String text(InputStream in) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
    while ((n = in.read(b)) > 0) o.write(b, 0, n);
    return o.toString("UTF-8");
  }

  void accept() {
    while (running) try { Socket s = server.accept(); pool.execute(() -> handle(s)); }
    catch (IOException e) { break; }
  }

  static String line(InputStream in) throws IOException {
    StringBuilder s = new StringBuilder(); int c;
    while ((c = in.read()) >= 0 && c != '\n' && s.length() < 8000) if (c != '\r') s.append((char)c);
    return s.toString();
  }

  void handle(Socket s) {
    try (Socket sock = s) {
      s.setSoTimeout(10000);
      InputStream in = new BufferedInputStream(s.getInputStream());
      String[] first = line(in).split(" ");
      if (first.length < 2) return;
      int len = 0; String h;
      while (!(h = line(in)).isEmpty()) if (h.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(h.substring(15).trim());
      if (len < 0 || len > 200000) return;
      byte[] bytes = new byte[len]; new DataInputStream(in).readFully(bytes);
      String body = new String(bytes, "UTF-8");
      android.net.Uri u = android.net.Uri.parse("http://x" + first[1]);
      String path = u.getPath(), qpin = u.getQueryParameter("pin");
      boolean host = s.getInetAddress().isLoopbackAddress() || (mode == 1 && KEY.equals(u.getQueryParameter("key")));
      boolean ok = host || pin.isEmpty() || pin.equals(qpin);
      String src = u.getQueryParameter("src"); if (src == null || !src.matches("[a-z0-9_-]{1,24}")) src = "screen";
      OutputStream out = s.getOutputStream();
      if (path.equals("/") || path.equals("/room")) {
        if (!ok) send(out, 200, "<form action='" + (path.equals("/") ? "/" : "/room") + "'>PIN <input type=password name=pin><button>View</button></form>");
        else send(out, 200, asset(path.equals("/") ? "viewer" : "room") + "<style>#fl" + (mode == 0 ? ",#snd" : "") + "{display:none}</style>");
      } else if (path.equals("/host") && host) send(out, 200, asset("host"));
      else if (!ok) send(out, 403, "Wrong PIN");
      else if (path.equals("/api/offer")) {
        if (mode == 0) { send(out, 200, answer(body.replaceAll(MDNS, s.getInetAddress().getHostAddress()))); return; }
        if (!ready.containsKey(src)) { send(out, 503, "Host is not sharing yet"); return; }
        Offer o = new Offer(); o.src = src; o.sdp = body.replaceAll(MDNS, s.getInetAddress().getHostAddress());
        waiting.put(o.id, o); pending.add(o);
        String a = o.answer.poll(20, TimeUnit.SECONDS); waiting.remove(o.id);
        if (a == null) send(out, 504, "No answer from host");
        else send(out, 200, a.replaceAll(MDNS, o.ip.startsWith("127.") ? s.getLocalAddress().getHostAddress() : o.ip));
      } else if (path.equals("/api/sources")) {
        StringBuilder j = new StringBuilder();
        for (String k : mode == 0 ? Collections.singleton("screen") : ready.keySet())
          j.append(j.length() > 0 ? "," : "").append("{\"id\":\"" + k + "\",\"label\":" + org.json.JSONObject.quote(mode == 0 ? "Phone" : ready.get(k)) + "}");
        send(out, 200, "{\"sources\":[" + j + "]}");
      } else if (path.equals("/api/log")) send(out, 200, "ok");
      else if (!host) send(out, 403, "Forbidden");
      else if (path.equals("/api/poll")) {
        Offer o = pending.poll(25, TimeUnit.SECONDS);
        while (o != null && !waiting.containsKey(o.id)) o = pending.poll();
        if (o == null) send(out, 204, ""); else send(out, 200, o.id + "\n" + o.src + "\n" + o.sdp);
      } else if (path.equals("/api/answer")) {
        Offer o = waiting.get(String.valueOf(u.getQueryParameter("id")));
        if (o != null) { o.ip = s.getInetAddress().getHostAddress(); o.answer.offer(body); }
        send(out, 200, "ok");
      } else if (path.equals("/api/ready")) {
        String label = u.getQueryParameter("label");
        if ("1".equals(u.getQueryParameter("on"))) ready.put(src, label == null ? src : label); else ready.remove(src);
        send(out, 200, "ok");
      } else if (path.equals("/api/links")) {
        StringBuilder j = new StringBuilder();
        for (String ip : Main.ips()) j.append(j.length() > 0 ? "," : "").append("\"http://" + ip + ":8080/\"");
        send(out, 200, "{\"pin\":" + org.json.JSONObject.quote(pin) + ",\"base\":[" + j + "]}");
      } else if (path.equals("/api/count")) send(out, 200, "ok");
      else send(out, 404, "Not found");
    } catch (Exception e) { Log.w("ss", "request", e); }
  }

  String asset(String n) throws IOException { try (InputStream in = getAssets().open(n + ".html")) { return text(in); } }

  static void send(OutputStream out, int code, String body) throws IOException {
    byte[] b = body.getBytes("UTF-8");
    String type = body.startsWith("<") ? "text/html" : body.startsWith("{") ? "application/json" : "text/plain";
    out.write(("HTTP/1.1 " + code + " X\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: " + b.length +
      "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
    out.write(b);
  }

  public void onDestroy() {
    running = false;
    try { if (server != null) server.close(); } catch (IOException e) {}
    for (PeerConnection p : peers) if (peers.remove(p)) p.dispose();
    try { if (capturer != null) capturer.stopCapture(); } catch (InterruptedException e) {}
    pool.shutdownNow();
  }
}
