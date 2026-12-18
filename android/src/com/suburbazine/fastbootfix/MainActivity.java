package com.suburbazine.fastbootfix;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
  private static final String TAG = "C4QdlBridge";
  private static final String ACTION_USB_PERM = "com.suburbazine.fastbootfix.USB_PERMISSION";
  private static final int BRIDGE_PORT = 9008;

  private UsbManager usbMgr;
  private TextView usbPill;
  private TextView bridgePill;
  private TextView loaderPill;
  private TextView logView;
  private ScrollView logScroll;
  private EditText cmdInput;
  private Button btnBridge;

  private final Object usbLock = new Object();
  private final Object opLock = new Object();
  private final AtomicInteger bridgeGen = new AtomicInteger(0);
  private final AtomicInteger ioLogCount = new AtomicInteger(0);
  private final AtomicBoolean localOpBusy = new AtomicBoolean(false);
  private final ExecutorService opExecutor = Executors.newSingleThreadExecutor();

  private volatile String activeDeviceName = null;
  private volatile ServerSocket serverSocket = null;
  private volatile UsbDeviceConnection usbConn = null;
  private volatile UsbInterface usbIntf = null;
  private volatile UsbEndpoint epIn = null;
  private volatile UsbEndpoint epOut = null;
  private volatile QdlEngine qdlEngine = null;

  private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
    @Override
    public void onReceive(Context ctx, Intent intent) {
      String action = intent.getAction();
      if (ACTION_USB_PERM.equals(action)) {
        UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
        appendLog("[usb] Permission granted=" + granted + " dev=" + (dev != null ? dev.getDeviceName() : "null"));
        if (granted && dev != null) {
          openUsbAndStartBridge(dev);
        }
        updateStatusPills();
      } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
        UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (dev != null && isQdlDevice(dev)) {
          appendLog("[usb] QDL device detached: " + dev.getDeviceName());
          closeUsbAndBridge();
          updateStatusPills();
        }
      } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
        UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (dev != null && isQdlDevice(dev)) {
          appendLog("[usb] QDL device attached: " + dev.getDeviceName());
          ensureUsbOpen(true);
        }
      }
    }
  };

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    requestWindowFeature(Window.FEATURE_NO_TITLE);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    getWindow().setDecorFitsSystemWindows(false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    usbMgr = (UsbManager) getSystemService(Context.USB_SERVICE);

    View root = buildUi();
    setContentView(root);
    WindowInsetsController wic = getWindow().getInsetsController();
    if (wic != null) {
      wic.setSystemBarsAppearance(0,
          WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
              | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }
    root.requestApplyInsets();

    IntentFilter f = new IntentFilter();
    f.addAction(ACTION_USB_PERM);
    f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
    f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
    registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);

    appendLog("C4 QDL Bridge v1.0.1 ready. Type 'help' or tap an action button.");
    scanDevices();
    ensureUsbOpen(true);
    updateStatusPills();
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    ensureUsbOpen(true);
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    closeUsbAndBridge();
    opExecutor.shutdownNow();
    try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
  }

  private int dp(int v) {
    return (int) TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
  }

  private GradientDrawable roundedBg(int fillColor, int strokeColor, int radiusDp) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(fillColor);
    gd.setCornerRadius(dp(radiusDp));
    if (strokeColor != 0) gd.setStroke(dp(1), strokeColor);
    return gd;
  }

  private TextView makePill(String text) {
    TextView tv = new TextView(this);
    tv.setText(text);
    tv.setTextSize(11f);
    tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    tv.setTextColor(Color.parseColor("#E6EDF3"));
    tv.setPadding(dp(8), dp(4), dp(8), dp(4));
    tv.setBackground(roundedBg(Color.parseColor("#161D2B"), Color.parseColor("#2A3548"), 8));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, dp(6), 0);
    tv.setLayoutParams(lp);
    return tv;
  }

  private Button makeActionButton(String label, int bgColor, int borderColor, View.OnClickListener listener) {
    Button b = new Button(this);
    b.setText(label);
    b.setAllCaps(false);
    b.setTextSize(13f);
    b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
    b.setTextColor(Color.parseColor("#F0F6FC"));
    b.setBackground(roundedBg(bgColor, borderColor, 10));
    b.setPadding(dp(8), dp(10), dp(8), dp(10));
    b.setMinimumHeight(dp(44));
    b.setOnClickListener(listener);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    lp.setMargins(dp(3), dp(3), dp(3), dp(3));
    b.setLayoutParams(lp);
    return b;
  }

  private View buildUi() {
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.parseColor("#0B0F17"));
    final int padH = dp(14);
    final int padV = dp(12);
    root.setPadding(padH, padV, padH, padV);
    root.setOnApplyWindowInsetsListener((v, insets) -> {
      Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
      Insets ime = insets.getInsets(WindowInsets.Type.ime());
      v.setPadding(
          sys.left + padH,
          sys.top + padV,
          sys.right + padH,
          Math.max(sys.bottom, ime.bottom) + padV);
      return WindowInsets.CONSUMED;
    });

    // Title header
    TextView title = new TextView(this);
    title.setText("C4 QDL Bridge");
    title.setTextSize(20f);
    title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
    title.setTextColor(Color.parseColor("#F0F6FC"));
    root.addView(title);

    TextView subtitle = new TextView(this);
    subtitle.setText("Qualcomm SDM845 Recovery Console & USB-TCP Bridge (:9008)");
    subtitle.setTextSize(12f);
    subtitle.setTextColor(Color.parseColor("#8B9BB4"));
    subtitle.setPadding(0, dp(2), 0, dp(8));
    root.addView(subtitle);

    // Status pills row
    LinearLayout pillsRow = new LinearLayout(this);
    pillsRow.setOrientation(LinearLayout.HORIZONTAL);
    pillsRow.setPadding(0, 0, 0, dp(10));
    usbPill = makePill("USB: SCANNING");
    bridgePill = makePill("BRIDGE: OFF");
    loaderPill = makePill("LOADER: --");
    pillsRow.addView(usbPill);
    pillsRow.addView(bridgePill);
    pillsRow.addView(loaderPill);
    root.addView(pillsRow);

    // Row 1: Primary scripted recovery actions
    LinearLayout row1 = new LinearLayout(this);
    row1.setOrientation(LinearLayout.HORIZONTAL);
    row1.addView(makeActionButton("Inspect Slots",
        Color.parseColor("#14333A"), Color.parseColor("#2DD4BF"),
        v -> runLocalOp("Inspect Slots", () -> doInspect(false))));
    row1.addView(makeActionButton("Recover Slot B",
        Color.parseColor("#133A2A"), Color.parseColor("#34D399"),
        v -> confirmRecover('b')));
    row1.addView(makeActionButton("Recover Slot A",
        Color.parseColor("#1A2D4A"), Color.parseColor("#60A5FA"),
        v -> confirmRecover('a')));
    root.addView(row1);

    // Row 2: Loader, Reset, Bridge toggle
    LinearLayout row2 = new LinearLayout(this);
    row2.setOrientation(LinearLayout.HORIZONTAL);
    row2.addView(makeActionButton("Fetch Loader",
        Color.parseColor("#2A2414"), Color.parseColor("#FBBF24"),
        v -> runFetchLoader()));
    row2.addView(makeActionButton("Firehose Reset",
        Color.parseColor("#3A1A1F"), Color.parseColor("#F87171"),
        v -> runLocalOp("Firehose Reset", this::doReset)));
    btnBridge = makeActionButton("Bridge: Restart",
        Color.parseColor("#1E2636"), Color.parseColor("#64748B"),
        v -> toggleOrRestartBridge());
    row2.addView(btnBridge);
    root.addView(row2);

    // Utility toolbar
    LinearLayout utilRow = new LinearLayout(this);
    utilRow.setOrientation(LinearLayout.HORIZONTAL);
    utilRow.setPadding(0, dp(4), 0, dp(6));
    utilRow.addView(makeActionButton("Scan USB",
        Color.parseColor("#151C28"), Color.parseColor("#334155"),
        v -> { scanDevices(); ensureUsbOpen(false); updateStatusPills(); }));
    utilRow.addView(makeActionButton("Copy Log",
        Color.parseColor("#151C28"), Color.parseColor("#334155"),
        v -> copyLogToClipboard()));
    utilRow.addView(makeActionButton("Clear",
        Color.parseColor("#151C28"), Color.parseColor("#334155"),
        v -> logView.setText("")));
    root.addView(utilRow);

    // Monospace terminal output
    logScroll = new ScrollView(this);
    logScroll.setBackground(roundedBg(Color.parseColor("#0D1117"), Color.parseColor("#243044"), 10));
    logScroll.setPadding(dp(10), dp(8), dp(10), dp(8));
    LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
    scrollLp.setMargins(0, dp(2), 0, dp(8));
    logScroll.setLayoutParams(scrollLp);

    logView = new TextView(this);
    logView.setTypeface(Typeface.MONOSPACE);
    logView.setTextSize(12f);
    logView.setTextColor(Color.parseColor("#A7F3D0"));
    logView.setTextIsSelectable(true);
    logScroll.addView(logView);
    root.addView(logScroll);

    // Interactive command bar (qdl>)
    LinearLayout cmdRow = new LinearLayout(this);
    cmdRow.setOrientation(LinearLayout.HORIZONTAL);
    cmdRow.setGravity(Gravity.CENTER_VERTICAL);

    TextView prompt = new TextView(this);
    prompt.setText("qdl> ");
    prompt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    prompt.setTextSize(14f);
    prompt.setTextColor(Color.parseColor("#34D399"));
    cmdRow.addView(prompt);

    cmdInput = new EditText(this);
    cmdInput.setHint("help | inspect | recover b | reset | raw <nop />");
    cmdInput.setHintTextColor(Color.parseColor("#586882"));
    cmdInput.setTextColor(Color.parseColor("#F0F6FC"));
    cmdInput.setTypeface(Typeface.MONOSPACE);
    cmdInput.setTextSize(13f);
    cmdInput.setSingleLine(true);
    cmdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    cmdInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
    cmdInput.setBackground(roundedBg(Color.parseColor("#131A26"), Color.parseColor("#2E3C54"), 8));
    cmdInput.setPadding(dp(10), dp(8), dp(10), dp(8));
    LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    inputLp.setMargins(0, 0, dp(6), 0);
    cmdInput.setLayoutParams(inputLp);
    cmdInput.setOnEditorActionListener((v, actionId, event) -> {
      if (actionId == EditorInfo.IME_ACTION_SEND
          || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
        submitCommand();
        return true;
      }
      return false;
    });
    cmdRow.addView(cmdInput);

    Button btnRun = new Button(this);
    btnRun.setText("Run");
    btnRun.setAllCaps(false);
    btnRun.setTextSize(13f);
    btnRun.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
    btnRun.setTextColor(Color.parseColor("#0B0F17"));
    btnRun.setBackground(roundedBg(Color.parseColor("#34D399"), 0, 8));
    btnRun.setPadding(dp(14), dp(8), dp(14), dp(8));
    btnRun.setMinimumHeight(dp(40));
    btnRun.setOnClickListener(v -> submitCommand());
    cmdRow.addView(btnRun);

    root.addView(cmdRow);
    return root;
  }

  private File programmerFile() {
    return new File(getFilesDir(), "programmer.bin");
  }

  private void updateStatusPills() {
    runOnUiThread(() -> {
      UsbDevice dev = findQdlDevice();
      if (usbConn != null && dev != null) {
        usbPill.setText(String.format(Locale.US, "USB: %04X:%04X", dev.getVendorId(), dev.getProductId()));
        usbPill.setBackground(roundedBg(Color.parseColor("#113328"), Color.parseColor("#34D399"), 8));
      } else if (dev != null) {
        usbPill.setText("USB: NEED PERM");
        usbPill.setBackground(roundedBg(Color.parseColor("#3A2A12"), Color.parseColor("#FBBF24"), 8));
      } else {
        usbPill.setText("USB: NO QDL");
        usbPill.setBackground(roundedBg(Color.parseColor("#2A161B"), Color.parseColor("#F87171"), 8));
      }

      boolean bridgeUp = serverSocket != null && !serverSocket.isClosed();
      bridgePill.setText(bridgeUp ? "BRIDGE: :9008 ON" : "BRIDGE: OFF");
      bridgePill.setBackground(bridgeUp
          ? roundedBg(Color.parseColor("#112C3A"), Color.parseColor("#38BDF8"), 8)
          : roundedBg(Color.parseColor("#161D2B"), Color.parseColor("#334155"), 8));
      btnBridge.setText(bridgeUp ? "Bridge: Stop" : "Bridge: Start");

      boolean hasLoader = programmerFile().exists() && programmerFile().length() > 100000;
      loaderPill.setText(hasLoader ? "LOADER: READY" : "LOADER: NONE");
      loaderPill.setBackground(hasLoader
          ? roundedBg(Color.parseColor("#113328"), Color.parseColor("#34D399"), 8)
          : roundedBg(Color.parseColor("#3A2A12"), Color.parseColor("#FBBF24"), 8));
    });
  }

  private void appendLog(String msg) {
    Log.i(TAG, msg);
    runOnUiThread(() -> {
      logView.append(msg + "\n");
      logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    });
  }

  private void copyLogToClipboard() {
    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
    if (cm != null) {
      cm.setPrimaryClip(ClipData.newPlainText("C4 QDL Bridge Log", logView.getText()));
      Toast.makeText(this, "Copied terminal log", Toast.LENGTH_SHORT).show();
    }
  }

  private void confirmRecover(char slot) {
    String slotUpper = String.valueOf(Character.toUpperCase(slot));
    int bootLun = (slot == 'a') ? 1 : 2;
    new AlertDialog.Builder(this)
        .setTitle("Recover Slot " + slotUpper + "?")
        .setMessage("This updates primary + backup GPTs across all UFS LUNs to make Slot " + slotUpper
            + " active with canonical Qualcomm Partition Type GUIDs, sets UFS Boot LUN to " + bootLun
            + ", verifies readback, and resets the Comma Four.\n\n/data (userdata) is never modified.")
        .setPositiveButton("Recover Slot " + slotUpper, (d, w) ->
            runLocalOp("Recover Slot " + slotUpper, () -> doRecoverSlot(slot, true)))
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void submitCommand() {
    String raw = cmdInput.getText().toString().trim();
    if (raw.isEmpty()) return;
    cmdInput.setText("");
    appendLog("qdl> " + raw);
    String[] parts = raw.split("\\s+", 2);
    String verb = parts[0].toLowerCase(Locale.US);
    String arg = parts.length > 1 ? parts[1].trim() : "";

    switch (verb) {
      case "help":
        appendLog("Commands:");
        appendLog("  scan               List attached USB devices");
        appendLog("  fetch              Download & SHA-256 verify programmer.bin");
        appendLog("  inspect [all]      Dump A/B GPT flags & Partition Type GUIDs");
        appendLog("  recover <a|b>      Set active slot + fix GUIDs + verify + reset");
        appendLog("  set-active <a|b>   Set active slot + fix GUIDs (no reset)");
        appendLog("  reset              Send Firehose <power value=\"reset\" />");
        appendLog("  storage            Query UFS <getstorageinfo />");
        appendLog("  raw <xml>          Send raw Firehose XML tag (e.g. raw <nop />)");
        appendLog("  bridge start|stop  Start or stop TCP USB bridge on 127.0.0.1:9008");
        appendLog("  clear              Clear terminal output");
        break;
      case "scan":
        scanDevices();
        ensureUsbOpen(false);
        updateStatusPills();
        break;
      case "fetch":
      case "fetch-loader":
        runFetchLoader();
        break;
      case "inspect":
        boolean allAb = "all".equalsIgnoreCase(arg);
        runLocalOp("Inspect", () -> doInspect(allAb));
        break;
      case "recover":
        if ("a".equalsIgnoreCase(arg) || "b".equalsIgnoreCase(arg)) {
          char s = Character.toLowerCase(arg.charAt(0));
          runLocalOp("Recover Slot " + Character.toUpperCase(s), () -> doRecoverSlot(s, true));
        } else {
          appendLog("Usage: recover a | recover b");
        }
        break;
      case "set-active":
        if ("a".equalsIgnoreCase(arg) || "b".equalsIgnoreCase(arg)) {
          char s = Character.toLowerCase(arg.charAt(0));
          runLocalOp("Set Active " + Character.toUpperCase(s), () -> doRecoverSlot(s, false));
        } else {
          appendLog("Usage: set-active a | set-active b");
        }
        break;
      case "reset":
        runLocalOp("Firehose Reset", this::doReset);
        break;
      case "storage":
        runLocalOp("Storage Info", () -> {
          QdlEngine eng = requireFirehoseEngine();
          appendLog(eng.sendRawXml("<getstorageinfo physical_partition_number=\"0\" />"));
        });
        break;
      case "raw":
        if (arg.isEmpty()) {
          appendLog("Usage: raw <nop />");
        } else {
          runLocalOp("Raw Firehose XML", () -> {
            QdlEngine eng = requireFirehoseEngine();
            appendLog(eng.sendRawXml(arg));
          });
        }
        break;
      case "bridge":
        if ("stop".equalsIgnoreCase(arg)) {
          stopTcpServerOnly();
          appendLog("[bridge] TCP server stopped (USB handle kept open).");
          updateStatusPills();
        } else if ("start".equalsIgnoreCase(arg) || arg.isEmpty()) {
          ensureUsbOpen(true);
        } else {
          appendLog("Usage: bridge start | bridge stop");
        }
        break;
      case "clear":
        logView.setText("");
        break;
      default:
        appendLog("Unknown command '" + verb + "'. Type 'help' for commands.");
    }
  }

  private void runFetchLoader() {
    opExecutor.execute(() -> {
      try {
        QdlEngine.fetchAndVerifyProgrammer(programmerFile(), this::appendLog);
      } catch (Exception e) {
        appendLog("[loader] ERROR: " + e.getMessage());
      } finally {
        updateStatusPills();
      }
    });
  }

  private interface ThrowingOp {
    void run() throws Exception;
  }

  private void runLocalOp(String label, ThrowingOp op) {
    if (!localOpBusy.compareAndSet(false, true)) {
      appendLog("[busy] Another QDL operation is already running.");
      return;
    }
    opExecutor.execute(() -> {
      boolean restartBridge = (serverSocket != null && !serverSocket.isClosed());
      try {
        synchronized (opLock) {
          appendLog("\n=== " + label + " ===");
          if (restartBridge) stopTcpServerOnly();
          if (usbConn == null) {
            UsbDevice dev = findQdlDevice();
            if (dev == null) {
              throw new IllegalStateException("No QDL device (3801/05c6:9008) attached.");
            }
            if (!usbMgr.hasPermission(dev)) {
              requestPerm(dev);
              throw new IllegalStateException("Requested USB permission — tap Allow, then retry.");
            }
            openUsbOnly(dev);
          }
          op.run();
        }
      } catch (Exception e) {
        appendLog("[err] " + e.getMessage());
      } finally {
        localOpBusy.set(false);
        if (restartBridge && usbConn != null) {
          startTcpServerLocked();
        }
        updateStatusPills();
      }
    });
  }

  private QdlEngine requireFirehoseEngine() throws Exception {
    if (!programmerFile().exists()) {
      QdlEngine.fetchAndVerifyProgrammer(programmerFile(), this::appendLog);
      updateStatusPills();
    }
    byte[] prog = QdlEngine.loadProgrammer(programmerFile());
    if (qdlEngine == null) {
      qdlEngine = new QdlEngine(usbConn, epIn, epOut, this::appendLog);
    }
    qdlEngine.ensureFirehose(prog);
    return qdlEngine;
  }

  private void doInspect(boolean allAb) throws Exception {
    QdlEngine eng = requireFirehoseEngine();
    List<String> lines = eng.inspectSlots(allAb);
    for (String l : lines) appendLog(l);
  }

  private void doRecoverSlot(char slot, boolean reset) throws Exception {
    QdlEngine eng = requireFirehoseEngine();
    appendLog("[gpt] Before:");
    for (String l : eng.inspectSlots(false)) appendLog(l);
    eng.setActiveSlot(slot);
    appendLog("[gpt] Verified after write:");
    for (String l : eng.inspectSlots(false)) appendLog(l);
    if (reset) {
      eng.resetDevice();
      appendLog("[done] Reset sent! Unplug from phone and reconnect normal OBD-C power to boot Slot "
          + Character.toUpperCase(slot) + ".");
    } else {
      appendLog("[done] Slot " + Character.toUpperCase(slot) + " updated (not reset yet).");
    }
  }

  private void doReset() throws Exception {
    QdlEngine eng = requireFirehoseEngine();
    eng.resetDevice();
    appendLog("[done] Firehose reset sent. Unplug USB host and reconnect normal OBD-C power.");
  }

  private void toggleOrRestartBridge() {
    if (serverSocket != null && !serverSocket.isClosed()) {
      stopTcpServerOnly();
      appendLog("[bridge] TCP bridge stopped.");
      updateStatusPills();
    } else {
      ensureUsbOpen(true);
    }
  }

  private static String hexPrefix(byte[] buf, int len) {
    int n = Math.min(len, 16);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n; i++) sb.append(String.format(Locale.US, "%02x", buf[i] & 0xff));
    return sb.toString();
  }

  private boolean isQdlDevice(UsbDevice d) {
    int vid = d.getVendorId();
    int pid = d.getProductId();
    return (vid == 0x3801 || vid == 0x05c6) && pid == 0x9008;
  }

  private UsbDevice findQdlDevice() {
    HashMap<String, UsbDevice> map = usbMgr.getDeviceList();
    for (UsbDevice d : map.values()) {
      if (isQdlDevice(d)) return d;
    }
    return null;
  }

  private void scanDevices() {
    HashMap<String, UsbDevice> map = usbMgr.getDeviceList();
    appendLog("[usb] Scan (" + map.size() + " devices):");
    for (UsbDevice d : map.values()) {
      appendLog(String.format(Locale.US, "  %s VID=%04x PID=%04x prod=%s qdl=%s perm=%s",
          d.getDeviceName(), d.getVendorId(), d.getProductId(), d.getProductName(),
          isQdlDevice(d), usbMgr.hasPermission(d)));
    }
  }

  private void requestPerm(UsbDevice dev) {
    Intent piIntent = new Intent(ACTION_USB_PERM);
    piIntent.setPackage(getPackageName());
    PendingIntent pi = PendingIntent.getBroadcast(this, 0, piIntent, PendingIntent.FLAG_MUTABLE);
    appendLog("[usb] Requesting permission for " + dev.getDeviceName() + "...");
    usbMgr.requestPermission(dev, pi);
  }

  private void ensureUsbOpen(boolean startTcpBridge) {
    UsbDevice dev = findQdlDevice();
    if (dev == null) {
      appendLog("[usb] No QDL device (3801/05c6:9008) detected.");
      updateStatusPills();
      return;
    }
    if (!usbMgr.hasPermission(dev)) {
      requestPerm(dev);
      updateStatusPills();
      return;
    }
    if (startTcpBridge) {
      openUsbAndStartBridge(dev);
    } else {
      new Thread(() -> {
        try {
          openUsbOnly(dev);
        } catch (Exception e) {
          appendLog("[usb] Open error: " + e.getMessage());
        } finally {
          updateStatusPills();
        }
      }, "QdlUsbOpen").start();
    }
  }

  private void openUsbOnly(UsbDevice dev) {
    synchronized (usbLock) {
      if (usbConn != null && dev.getDeviceName().equals(activeDeviceName)) {
        return;
      }
      closeUsbOnlyLocked();
      UsbInterface intf = dev.getInterface(0);
      UsbEndpoint inEp = null, outEp = null;
      for (int i = 0; i < intf.getEndpointCount(); i++) {
        UsbEndpoint ep = intf.getEndpoint(i);
        if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
          if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
          else outEp = ep;
        }
      }
      if (inEp == null || outEp == null) {
        throw new IllegalStateException("Missing bulk endpoints on USB interface 0");
      }
      UsbDeviceConnection conn = usbMgr.openDevice(dev);
      if (conn == null) {
        throw new IllegalStateException("openDevice() returned null");
      }
      // Do NOT call setConfiguration() or setInterface() — SDM845 PBL breaks Bulk OUT
      // on redundant SET_INTERFACE(0,0) / SET_CONFIGURATION(1).
      if (!conn.claimInterface(intf, true)) {
        conn.close();
        throw new IllegalStateException("claimInterface(0) failed");
      }
      usbConn = conn;
      usbIntf = intf;
      epIn = inEp;
      epOut = outEp;
      qdlEngine = null;
      activeDeviceName = dev.getDeviceName();
      appendLog(String.format(Locale.US, "[usb] Opened clean: epIn=0x%02x epOut=0x%02x dev=%s",
          inEp.getAddress(), outEp.getAddress(), dev.getDeviceName()));
    }
  }

  private void closeUsbOnlyLocked() {
    qdlEngine = null;
    activeDeviceName = null;
    try {
      if (usbConn != null) {
        if (usbIntf != null) usbConn.releaseInterface(usbIntf);
        usbConn.close();
      }
    } catch (Exception ignored) {}
    usbConn = null;
    usbIntf = null;
    epIn = null;
    epOut = null;
  }

  private void stopTcpServerOnly() {
    synchronized (usbLock) {
      bridgeGen.incrementAndGet();
      try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
      serverSocket = null;
    }
  }

  private void closeUsbAndBridge() {
    synchronized (usbLock) {
      bridgeGen.incrementAndGet();
      try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
      serverSocket = null;
      closeUsbOnlyLocked();
    }
  }

  private void openUsbAndStartBridge(UsbDevice dev) {
    new Thread(() -> {
      try {
        openUsbOnly(dev);
        startTcpServerLocked();
      } catch (Exception e) {
        appendLog("[bridge] Start error: " + e.getMessage());
      } finally {
        updateStatusPills();
      }
    }, "QdlBridgeInit").start();
  }

  private void startTcpServerLocked() {
    final int myGen;
    final ServerSocket ss;
    synchronized (usbLock) {
      if (usbConn == null) return;
      if (serverSocket != null && !serverSocket.isClosed()) return;
      myGen = bridgeGen.incrementAndGet();
      try {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), BRIDGE_PORT));
        serverSocket = ss;
      } catch (Exception e) {
        appendLog("[bridge] Bind :" + BRIDGE_PORT + " failed: " + e.getMessage());
        return;
      }
    }
    ioLogCount.set(0);
    appendLog(String.format(Locale.US, "QDL_BRIDGE_READY v4 port=%d maxPktIn=%d maxPktOut=%d dev=%s",
        BRIDGE_PORT, epIn.getMaxPacketSize(), epOut.getMaxPacketSize(), activeDeviceName));
    updateStatusPills();

    new Thread(() -> {
      try {
        while (bridgeGen.get() == myGen) {
          Socket client = ss.accept();
          client.setTcpNoDelay(true);
          appendLog("[bridge] Host client connected: " + client.getRemoteSocketAddress());
          handleClient(client, myGen);
          appendLog("[bridge] Host client disconnected");
        }
      } catch (Exception e) {
        if (bridgeGen.get() == myGen) {
          appendLog("[bridge] Stopped: " + e.getMessage());
        }
      } finally {
        synchronized (usbLock) {
          if (bridgeGen.get() == myGen) {
            try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
          }
        }
        updateStatusPills();
      }
    }, "QdlBridgeAccept-" + myGen).start();
  }

  private void handleClient(Socket client, int myGen) {
    ExecutorService readExec = Executors.newSingleThreadExecutor();
    ExecutorService writeExec = Executors.newSingleThreadExecutor();
    final Object outLock = new Object();
    try (Socket s = client;
         DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
         DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()))) {
      while (bridgeGen.get() == myGen) {
        final int reqId;
        try {
          reqId = in.readInt();
        } catch (EOFException eof) {
          break;
        }
        final int cmd = in.readUnsignedByte();
        if (cmd == 0x01) {
          final int maxLen = in.readInt();
          final int timeoutMs = in.readInt();
          readExec.execute(() -> {
            byte[] buf = new byte[Math.max(1, maxLen)];
            int r = -1;
            long t0 = System.currentTimeMillis();
            try {
              UsbDeviceConnection c = usbConn;
              UsbEndpoint ep = epIn;
              if (c != null && ep != null) {
                r = c.bulkTransfer(ep, buf, maxLen, timeoutMs);
              }
            } catch (Exception e) {
              Log.w(TAG, "READ err: " + e);
              r = -2;
            }
            if (ioLogCount.incrementAndGet() <= 20) {
              Log.i(TAG, "IO READ max=" + maxLen + " -> ret=" + r + " (" + (System.currentTimeMillis() - t0)
                  + "ms) hex=" + (r > 0 ? hexPrefix(buf, r) : ""));
            }
            synchronized (outLock) {
              try {
                out.writeInt(reqId);
                out.writeInt(r);
                if (r > 0) out.write(buf, 0, r);
                out.flush();
              } catch (Exception ignored) {}
            }
          });
        } else if (cmd == 0x02) {
          final int timeoutMs = in.readInt();
          final int dataLen = in.readInt();
          final byte[] data = new byte[dataLen];
          if (dataLen > 0) in.readFully(data);
          writeExec.execute(() -> {
            int w = -1;
            long t0 = System.currentTimeMillis();
            try {
              UsbDeviceConnection c = usbConn;
              UsbEndpoint ep = epOut;
              if (c != null && ep != null) {
                w = c.bulkTransfer(ep, data, dataLen, timeoutMs);
              }
            } catch (Exception e) {
              Log.w(TAG, "WRITE err: " + e);
              w = -2;
            }
            if (ioLogCount.incrementAndGet() <= 20) {
              Log.i(TAG, "IO WRITE len=" + dataLen + " -> ret=" + w + " (" + (System.currentTimeMillis() - t0)
                  + "ms) hex=" + (dataLen > 0 ? hexPrefix(data, dataLen) : ""));
            }
            synchronized (outLock) {
              try {
                out.writeInt(reqId);
                out.writeInt(w);
                out.flush();
              } catch (Exception ignored) {}
            }
          });
        } else if (cmd == 0x03) {
          int pkt = (epIn != null) ? epIn.getMaxPacketSize() : 512;
          synchronized (outLock) {
            out.writeInt(reqId);
            out.writeInt(pkt);
            out.flush();
          }
        } else if (cmd == 0x04) {
          synchronized (outLock) {
            out.writeInt(reqId);
            out.writeInt(0);
            out.flush();
          }
        } else {
          appendLog("[bridge] Unknown cmd: " + cmd);
          break;
        }
      }
    } catch (Exception e) {
      appendLog("[bridge] IO ended: " + e.getMessage());
    } finally {
      readExec.shutdownNow();
      writeExec.shutdownNow();
    }
  }
}
