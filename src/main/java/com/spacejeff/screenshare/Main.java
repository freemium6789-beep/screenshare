package com.spacejeff.screenshare;
import android.app.*; import android.content.*; import android.os.*; import android.widget.*;
import android.media.projection.MediaProjectionManager;
import java.net.*; import java.util.*;

public class Main extends Activity {
  Spinner mode; EditText relay, pin; TextView info;
  public void onCreate(Bundle b) {
    super.onCreate(b);
    LinearLayout l = new LinearLayout(this); l.setOrientation(1); l.setPadding(32,64,32,32);
    mode = new Spinner(this);
    mode.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
      new String[]{"1) Standalone - share this screen","2) Relay only","3) Present through a relay"}));
    relay = new EditText(this); relay.setHint("Relay address (mode 3)"); relay.setText(getPreferences(0).getString("relay","192.168.1.121:8080"));
    pin = new EditText(this); pin.setHint("Viewer PIN (optional, modes 1 and 2)");
    Button go = new Button(this); go.setText("Start");
    Button stop = new Button(this); stop.setText("Stop");
    info = new TextView(this); info.setTextIsSelectable(true); info.setTextSize(16);
    for (android.view.View v : new android.view.View[]{mode, relay, pin, go, stop, info}) l.addView(v);
    setContentView(l);
    if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
    go.setOnClickListener(v -> {
      getPreferences(0).edit().putString("relay", relay.getText().toString().trim()).apply();
      if (mode.getSelectedItemPosition() == 1) start(null);
      else startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
    });
    stop.setOnClickListener(v -> { stopService(new Intent(this, Share.class)); info.setText("Stopped"); });
  }
  protected void onActivityResult(int q, int result, Intent data) { if (q == 1 && result == RESULT_OK) start(data); }
  void start(Intent projection) {
    int m = mode.getSelectedItemPosition();
    String p = pin.getText().toString().trim(), r = relay.getText().toString().trim();
    stopService(new Intent(this, Share.class));
    new Handler().postDelayed(() -> startForegroundService(new Intent(this, Share.class)
      .putExtra("mode", m).putExtra("pin", p).putExtra("relay", r).putExtra("projection", projection)), 500);
    String q = p.isEmpty() ? "" : "?pin=" + Uri_(p);
    StringBuilder s = new StringBuilder(m == 2 ? "Presenting. Viewers open:\nhttp://" + r + "/" : "Viewers open:\n");
    if (m != 2) for (String ip : ips()) s.append("http://" + ip + ":8080/" + q + "\n");
    info.setText(s);
  }
  static String Uri_(String s) { return android.net.Uri.encode(s); }
  static List<String> ips() {
    List<String> out = new ArrayList<>();
    try {
      for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
        for (InetAddress a : Collections.list(n.getInetAddresses()))
          if (a instanceof Inet4Address && !a.isLoopbackAddress()) out.add(a.getHostAddress());
    } catch (Exception e) {}
    return out;
  }
}
