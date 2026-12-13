package com.anfang.toolbox.uvc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.provider.MediaStore;

import com.serenegiant.usb.UVCCamera;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * USB（UVC）采集卡画面。
 *
 * 原生通道走 libuvc（saki4510t/UVCCamera 的 libUVCCamera.so），它用 UsbDeviceConnection
 * 的文件描述符 + USBFS 的等时（isochronous）URB 直接读视频，Java 层做不到这件事。
 * 采集卡常见输出是 MJPEG，所以优先协商 1920×1080@30 MJPEG，失败再退 1080p/720p 其它格式。
 */
public class UvcActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "AnFangUvc";
    private static final String ACTION_USB_PERMISSION = "com.anfang.toolbox.uvc.USB_PERMISSION";
    /** 申请 CAMERA 的请求码：UVC 设备在系统层强制要求 CAMERA，否则 USB 访问会被秒拒 */
    private static final int REQ_CAMERA = 7001;

    private UsbManager usbManager;
    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UvcControlBlock controlBlock;
    private UVCCamera camera;

    private SurfaceView surfaceView;
    private TextView statusView;
    private LinearLayout errorPanel;
    private TextView errorText;
    private boolean controlsProbed;
    private boolean surfaceReady;
    private boolean opened;
    private boolean starting;
    private Handler handler;
    private Runnable permissionPoller;
    private boolean permissionRetried;
    private long permissionDeadline;
    /** 等窗口拿到焦点后再弹授权框 */
    private boolean pendingPermission;
    private String pendingStatus;
    /** 系统直接回「拒绝」的次数，连拒两次才判失败 */
    private int denyCount;
    private String lastGranted = "未收到";
    /** 已经试过一次「跳过 hasPermission 直接 openDevice」 */
    private boolean directProbeDone;
    /** 已经进入系统授权申请流程，避免重复申请 */
    private boolean permissionFlowStarted;

    //====================== 预览界面（叠层控制条 / 分辨率 HUD / 主题） ======================
    private static final String PREFS = "uvc-ui";
    /** 叠层 5 秒无操作自动隐藏 */
    private static final long CHROME_TIMEOUT = 5000L;

    private FrameLayout root;
    /** 视频舞台：黑边区域，SurfaceView 在这里按比例摆放 */
    private FrameLayout stage;
    private View tapLayer;
    private LinearLayout dock;
    private LinearLayout hud;
    private TextView hudInfo;
    private Button recordBtn;
    private Button modeBtn;
    private LinearLayout sizePanel;
    private java.util.List<Button> chips = new java.util.ArrayList<Button>();

    /** 当前协商到的视频尺寸，用于计算画面比例 */
    private int videoWidth = 1920;
    private int videoHeight = 1080;
    private float videoFps = 30f;
    private String curFormat = "MJPEG";
    private Size curSize;
    /** true = 满屏（裁切铺满），false = 自适应（完整显示，留黑边） */
    private boolean fillMode;
    /** 亮色主题 */
    private boolean lightTheme;
    private boolean chromeVisible = true;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable hideChromeTask = new Runnable() {
        @Override
        public void run() {
            if (sizePanel != null && sizePanel.getVisibility() == View.VISIBLE) return;
            if (errorPanel != null && errorPanel.getVisibility() == View.VISIBLE) return;
            if (!opened) return; // 还没出画面（授权中/报错）时保持可见
            chromeVisible = false;
            if (dock != null) dock.setVisibility(View.GONE);
            if (hud != null) hud.setVisibility(View.GONE);
            if (statusView != null) statusView.setVisibility(View.GONE);
        }
    };

    //================================= 录屏（帧级，只录视频画面） =================================
    /** 采集卡画面 → GL 纹理 → 屏幕 + 编码器，录屏不会带上按钮/HUD */
    private UvcGlPipe glPipe;
    private int pipeW;
    private int pipeH;
    private boolean recording;
    private long recordStartedAt;
    private long recordSeconds = -1;
    private final Runnable recordTicker = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            long seconds = (System.currentTimeMillis() - recordStartedAt) / 1000L;
            if (seconds != recordSeconds) {
                recordSeconds = seconds;
                updateRecordButton();
            }
            uiHandler.postDelayed(this, 500L);
        }
    };

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice gone = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (gone != null && device != null && gone.getDeviceName().equals(device.getDeviceName())) {
                    stopPermissionPolling();
                    releaseCamera();
                    device = null;
                    showError("采集卡已拔出。重新插好后点「重新检测」。");
                }
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                // 插卡瞬间系统往往还没把权限给过来，这里重新检测一次
                if (device == null) {
                    device = pickVideoDevice();
                    if (device != null) requestUsbPermission("检测到采集卡，正在申请 USB 权限…");
                }
                return;
            }
            if (!ACTION_USB_PERMISSION.equals(action)) return;

            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            lastGranted = String.valueOf(granted);
            trace("broadcast granted=" + granted + " hasPermission="
                    + (device != null && usbManager.hasPermission(device)));
            // 广播里的 granted 在部分 ROM（EMUI/MIUI/OriginOS）上不可信，一律回查 hasPermission 再决定
            if (granted || (device != null && usbManager.hasPermission(device))) {
                stopPermissionPolling();
                startCamera();
                return;
            }
            // 有些系统会先把「拒绝」塞回来（用户还没看到弹窗），给它一次重来的机会
            denyCount++;
            if (denyCount <= 2 && device != null && !opened) {
                setStatus("系统暂未授权（第 " + denyCount + " 次）。稍后自动再申请一次，请留意屏幕上的弹窗并点「允许」。");
                if (handler != null) {
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!opened && device != null && !usbManager.hasPermission(device)) {
                                firePermissionDialog();
                            }
                        }
                    }, 1200L);
                }
                return;
            }
            failPermission();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        buildUi();

        handler = new Handler(Looper.getMainLooper());
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(permissionReceiver, filter);
        }

        importOldRecordings();
        ensureCameraThenStart();
    }

    /**
     * Android 的 UsbUserSettingsManager 在给「视频类」USB 设备授权前，强制要求调用方已持有 CAMERA 权限；
     * 没有就既不给弹窗、也秒回 granted=false（华为/小米/EMUI 的日志是
     * "Camera permission required for USB video class devices"）。
     * 所以进画面第一件事是把相机权限要到手。
     */
    private void ensureCameraThenStart() {
        if (Build.VERSION.SDK_INT < 23) {
            startFromIntentOrDetect();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startFromIntentOrDetect();
            return;
        }
        trace("camera permission missing，先申请相机权限");
        hideError();
        setStatus("USB 采集卡属于视频类设备，系统要求先授予「相机」权限才能读取画面。\n请在弹窗里点「允许」。");
        try {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, REQ_CAMERA);
        } catch (Throwable error) {
            trace("requestPermissions FAILED " + error);
            startFromIntentOrDetect();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        trace("camera permission result=" + granted);
        if (granted) {
            startFromIntentOrDetect();
            return;
        }
        // 用户拒了：给一条能照着做的路，并允许再次申请
        showError("没有相机权限，系统就不会把 USB 采集卡的访问权交给本应用（Android 对视频类 USB 设备强制要求 CAMERA 权限）。\n\n"
                + "点下面的「重试授权」会再次弹出申请框；如果之前勾了「不再询问」，请到：\n"
                + "设置 → 应用 → 安防工具箱 → 权限 → 相机 → 允许。\n\n"
                + "系统当前认到的 USB 设备：" + deviceDump());
    }

    /** 原有的启动逻辑：先从 attach intent 拿设备，拿不到就自己检测 + 申请 USB 权限。 */
    private void startFromIntentOrDetect() {
        // 从「插入 USB 设备 → 用本应用打开」进来时，系统通常已经把权限给了，设备在 intent 里
        UsbDevice fromIntent = readIntentDevice();
        if (fromIntent != null) {
            device = fromIntent;
            hideError();
            setStatus("已通过系统授权打开 " + describe(device));
            startCamera();
            return;
        }
        checkAndOpen();
    }

    private UsbDevice readIntentDevice() {
        try {
            Intent intent = getIntent();
            if (intent == null) return null;
            if (!UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) return null;
            UsbDevice item = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (item == null) return null;
            // 从「要打开 xx 来处理 USB 设备吗」进来时，系统不一定同步把权限标好，
            // 这里照样把设备交给后面的流程：先直接 openDevice，打不开再申请权限。
            trace("intent ATTACHED device=" + describe(item)
                    + " hasPermission=" + usbManager.hasPermission(item));
            return item;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 把当前系统认到的 USB 设备全列出来，出问题时截图就能定位是没插好还是不认卡。 */
    private String deviceDump() {
        StringBuilder builder = new StringBuilder();
        try {
            for (UsbDevice item : usbManager.getDeviceList().values()) {
                builder.append("\n· ").append(describe(item));
                builder.append("  class=").append(item.getDeviceClass());
                builder.append(" ifs=").append(item.getInterfaceCount());
                for (int i = 0; i < item.getInterfaceCount(); i++) {
                    builder.append(" [").append(i).append(":cls=")
                            .append(item.getInterface(i).getInterfaceClass()).append("]");
                }
                builder.append(usbManager.hasPermission(item) ? " 已授权" : " 未授权");
            }
        } catch (Throwable error) {
            builder.append("（读取失败：").append(error.getClass().getSimpleName()).append("）");
        }
        return builder.length() == 0 ? "\n（系统没有识别到任何 USB 设备）" : builder.toString();
    }

    /** 检测采集卡 → 有权限直接开，没权限就申请（轮询兜底，不信任广播）。 */
    private void checkAndOpen() {
        device = pickVideoDevice();
        trace("checkAndOpen device=" + (device == null ? "null" : describe(device))
                + " hasPermission=" + (device != null && usbManager.hasPermission(device))
                + " hasFocus=" + hasWindowFocus());
        if (device == null) {
            showError("没有检测到 UVC（视频类）USB 设备。检查：① OTG 转接头工作在主机模式；② 采集卡供电；③ 换一根支持数据传输的线；④ HDMI 输入端要有信号，部分采集卡没信号时不枚举视频接口。\n\n"
                    + "系统当前认到的 USB 设备：" + deviceDump());
            return;
        }
        if (usbManager.hasPermission(device)) {
            hideError();
            startCamera();
            return;
        }
        // 部分 ROM（实测 vivo X300 / Android 17）里系统其实已经把设备授权给了本应用，
        // 但 Java 层 hasPermission() 一直返回 false、requestPermission() 也秒回 granted=false 且不弹窗。
        // 先直接试着打开一次：openDevice 能成功就说明权限实际是通的，完全不需要走弹窗。
        if (!directProbeDone) {
            directProbeDone = true;
            trace("directProbe: hasPermission=false uid=" + android.os.Process.myUid()
                    + " pkg=" + getPackageName() + " uidOfPkg=" + getApplicationInfo().uid
                    + " device=" + device.getDeviceName() + "，直接尝试 openDevice");
            setStatus("系统权限查询返回「未授权」，正在直接尝试打开采集卡…");
            startCamera();
            return;
        }
        // 等窗口真正拿到焦点再弹权限框：Activity 还没 resume / 还没拿到焦点时申请，
        // EMUI 与 OriginOS 会直接回「拒绝」而且不弹任何框（实测 vivo X300 / Android 17 就是这现象）
        pendingStatus = "已找到 " + describe(device) + "，正在申请 USB 权限…\n请在系统弹窗里选「允许」";
        pendingPermission = true;
        permissionFlowStarted = true;
        denyCount = 0;
        setStatus(pendingStatus);
        if (hasWindowFocus()) {
            pendingPermission = false;
            requestUsbPermission(pendingStatus);
        } else if (handler != null) {
            // 兜底：焦点回调万一不来，1.5 秒后照样申请
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (pendingPermission && device != null && !opened) {
                        pendingPermission = false;
                        requestUsbPermission(pendingStatus);
                    }
                }
            }, 1500L);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && pendingPermission && device != null && !opened) {
            pendingPermission = false;
            requestUsbPermission(pendingStatus);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTop 复用同一个页面时，如果还没出画面就再试一次
        if (!opened) checkAndOpen();
    }

    private void requestUsbPermission(String status) {
        setStatus(status);
        firePermissionDialog();
        startPermissionPolling();
    }

    /** 只弹授权框，不动轮询（轮询里二次申请时用，避免把轮询重启）。 */
    private void firePermissionDialog() {
        // Android 14（targetSdk 34）起禁止「隐式 Intent + FLAG_MUTABLE」的 PendingIntent，
        // 必须把 Intent 显式指向自己的包名（setPackage），否则 getBroadcast 直接抛 IllegalArgumentException，
        // 系统连授权弹窗都不会弹、还会静默回一个 granted=false。
        try {
            Intent intent = new Intent(ACTION_USB_PERMISSION);
            intent.setPackage(getPackageName());
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, intent, flags);
            trace("requestPermission -> device=" + describe(device) + " flags=" + flags + " pkg=" + getPackageName());
            usbManager.requestPermission(device, pi);
            trace("requestPermission returned ok");
        } catch (Throwable throwable) {
            trace("requestPermission FAILED " + throwable.getClass().getName() + " " + throwable.getMessage());
            Log.w(TAG, "requestPermission failed", throwable);
        }
    }

    /** 系统弹窗可能被吞、广播可能收不到，所以每 400ms 主动查一次 hasPermission。 */
    private void startPermissionPolling() {
        stopPermissionPolling();
        permissionRetried = false;
        final long startAt = System.currentTimeMillis();
        permissionDeadline = startAt + 25000L;
        permissionPoller = new Runnable() {
            @Override
            public void run() {
                if (opened || starting) return;
                if (device != null && usbManager.hasPermission(device)) {
                    hideError();
                    setStatus("已获得 USB 权限，正在打开采集卡…");
                    startCamera();
                    return;
                }
                long now = System.currentTimeMillis();
                // 部分 ROM 第一次 requestPermission 的弹窗会被吞，6 秒还没回音就再申请一次
                if (!permissionRetried && now - startAt > 6000L) {
                    permissionRetried = true;
                    setStatus("还没收到授权结果，正在再申请一次 USB 权限…");
                    firePermissionDialog();
                }
                if (now >= permissionDeadline) {
                    failPermission();
                    return;
                }
                if (handler != null) handler.postDelayed(this, 400);
            }
        };
        if (handler != null) handler.postDelayed(permissionPoller, 400);
    }

    private void stopPermissionPolling() {
        if (handler != null && permissionPoller != null) handler.removeCallbacks(permissionPoller);
        permissionPoller = null;
    }

    private void failPermission() {
        stopPermissionPolling();
        boolean cameraOk = Build.VERSION.SDK_INT < 23
                || checkSelfPermission(android.Manifest.permission.CAMERA)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        showError("系统没有把采集卡的 USB 访问权限给本应用，读不到画面。\n\n"
                + "系统返回：granted=" + lastGranted + "，申请次数 " + denyCount + " 次；相机权限="
                + (cameraOk ? "已授权" : "未授权") + "。\n\n"
                + (cameraOk ? ""
                    : "原因基本可以确定：Android 对「视频类 USB 设备」强制要求 CAMERA 权限，没有这个权限时系统会直接静默拒绝、连询问弹窗都不给。请点「重试授权」并在弹窗里选允许。\n\n")
                + "如果相机权限已经给了还不行，可以按顺序试：\n"
                + "1. 拔掉采集卡 → 重新插上：插入瞬间系统通常会弹「是否允许安防工具箱访问 USB 设备」，点允许，画面会自动出来；\n"
                + "2. 如果插上后没有任何弹窗，先停用其它同类 App（例如「USB 摄像头」），再拔插一次——它可能被系统记成了该采集卡的默认应用；\n"
                + "3. 换一台手机（Android 9~12 的机型最省事）插同一张卡验证，画面能出说明采集卡和 App 都是好的；\n"
                + "4. 部分机型需要在 设置 → 应用 → 安防工具箱 → 权限 里把 USB/存储相关开关全部打开后再试。\n\n"
                + "系统当前认到的 USB 设备：" + deviceDump());
    }

    private void buildUi() {
        lightTheme = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("light", false);
        fillMode = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("fill", false);

        root = new FrameLayout(this);
        root.setBackgroundColor(colorBg());

        // 舞台：视频按比例摆在这里，四周留黑边
        stage = new FrameLayout(this);
        stage.setBackgroundColor(colorBg());
        stage.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                layoutVideo();
            }
        });
        root.addView(stage, matchParent());

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        stage.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 点画面切换控制条：显示 → 再点隐藏；显示后 5 秒无操作自动隐藏
        tapLayer = new View(this);
        tapLayer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (sizePanel != null && sizePanel.getVisibility() == View.VISIBLE) {
                    sizePanel.setVisibility(View.GONE);
                    return;
                }
                if (chromeVisible) {
                    hideChrome();
                } else {
                    showChrome();
                }
            }
        });
        stage.addView(tapLayer, matchParent());

        statusView = new TextView(this);
        statusView.setTextColor(colorText());
        statusView.setTextSize(12f);
        statusView.setPadding(dp(10), dp(6), dp(10), dp(6));
        statusView.setBackground(roundRect(colorChip(), colorStroke(), dp(8)));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = dp(12);
        lp.topMargin = dp(12);
        root.addView(statusView, lp);

        buildDock();
        buildHud();
        buildSizePanel();
        buildErrorPanel(root);

        setContentView(root);
        applyTheme();
        chromeVisible = true;
        scheduleHide();
    }

    private FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    //======================================================================================
    // 左侧竖排控制条：返回 / 截屏 / 录像 / 分辨率 / 满屏·自适应
    //======================================================================================

    private void buildDock() {
        dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setGravity(Gravity.CENTER);

        dock.addView(chip("返回", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        }));
        dock.addView(chip("截屏", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                takeScreenshot();
                showChrome();
            }
        }));

        recordBtn = chip("录屏", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleRecording();
                // 录屏中按钮要一直可点，不能再自动藏起来
                if (recording) {
                    showChrome();
                    uiHandler.removeCallbacks(hideChromeTask);
                } else {
                    showChrome();
                }
            }
        });
        dock.addView(recordBtn);

        dock.addView(chip("分辨率", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleSizePanel();
                showChrome();
            }
        }));

        modeBtn = chip(fillMode ? "自适应" : "满屏", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fillMode = !fillMode;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("fill", fillMode).apply();
                modeBtn.setText(fillMode ? "自适应" : "满屏");
                layoutVideo();
                showChrome();
            }
        });
        dock.addView(modeBtn);

        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        dlp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        dlp.leftMargin = dp(12);
        root.addView(dock, dlp);
    }

    /** 右上角 HUD：分辨率 + 帧率，以及亮色/暗色主题切换 */
    private void buildHud() {
        hud = new LinearLayout(this);
        hud.setOrientation(LinearLayout.VERTICAL);
        hud.setGravity(Gravity.END);

        hudInfo = new TextView(this);
        hudInfo.setTextSize(12f);
        hudInfo.setTypeface(android.graphics.Typeface.MONOSPACE);
        hudInfo.setPadding(dp(10), dp(6), dp(10), dp(6));
        hudInfo.setBackground(roundRect(colorChip(), colorStroke(), dp(8)));
        hudInfo.setText("1920×1080 · 30fps");
        hud.addView(hudInfo);

        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.TOP | Gravity.END;
        hlp.rightMargin = dp(16);
        hlp.topMargin = dp(12);
        root.addView(hud, hlp);
    }

    /** 分辨率选择面板，浮在左侧控制条右边 */
    private void buildSizePanel() {
        sizePanel = new LinearLayout(this);
        sizePanel.setOrientation(LinearLayout.VERTICAL);
        sizePanel.setPadding(dp(12), dp(10), dp(12), dp(10));
        sizePanel.setBackground(roundRect(colorChip(), colorStroke(), dp(10)));
        sizePanel.setVisibility(View.GONE);

        TextView title = new TextView(this);
        title.setText("选择分辨率");
        title.setTextColor(colorText());
        title.setTextSize(12f);
        sizePanel.addView(title);

        ScrollView scroll = new ScrollView(this);
        final LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setId(android.R.id.list);
        scroll.addView(rows);
        sizePanel.addView(scroll, new LinearLayout.LayoutParams(dp(190), dp(210)));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        slp.leftMargin = dp(112);
        root.addView(sizePanel, slp);
    }

    /** 授权/打开失败时的说明面板，带「重试授权 / 重新检测 / 返回」 */
    private void buildErrorPanel(FrameLayout root) {
        errorPanel = new LinearLayout(this);
        errorPanel.setOrientation(LinearLayout.VERTICAL);
        errorPanel.setBackgroundColor(lightTheme ? 0xF7FFFFFF : 0xF20B0F14);
        errorPanel.setPadding(dp(24), dp(24), dp(24), dp(24));
        errorPanel.setVisibility(View.GONE);

        errorText = new TextView(this);
        errorText.setTextColor(colorText());
        errorText.setTextSize(13f);
        errorText.setLineSpacing(6f, 1f);
        errorPanel.addView(errorText);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        Button retry = new Button(this);
        retry.setText("重试授权");
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideError();
                releaseCamera();
                directProbeDone = false;
                permissionFlowStarted = false;
                ensureCameraThenStart();
            }
        });
        buttons.addView(retry);

        Button rescan = new Button(this);
        rescan.setText("重新检测");
        rescan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideError();
                releaseCamera();
                device = null;
                directProbeDone = false;
                permissionFlowStarted = false;
                checkAndOpen();
            }
        });
        buttons.addView(rescan);

        Button back = new Button(this);
        back.setText("返回");
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        buttons.addView(back);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(18);
        errorPanel.addView(buttons, blp);

        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.CENTER;
        elp.leftMargin = dp(24);
        elp.rightMargin = dp(24);
        root.addView(errorPanel, elp);
    }

    private Button chip(String text, boolean accent, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(13f);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(16), dp(9), dp(16), dp(9));
        button.setBackground(roundRect(colorChip(), colorStroke(), dp(22)));
        button.setTextColor(colorText());
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        button.setLayoutParams(lp);
        chips.add(button);
        return button;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        if (stroke != 0) drawable.setStroke(1, stroke);
        return drawable;
    }

    //====================== 主题 ======================
    private int colorBg() {
        return lightTheme ? 0xFFF1F4F8 : 0xFF0B0F14;
    }

    private int colorChip() {
        return lightTheme ? 0xF7FFFFFF : 0xCC11161D;
    }

    private int colorStroke() {
        return lightTheme ? 0xFFD6DEE9 : 0x33FFFFFF;
    }

    private int colorText() {
        return lightTheme ? 0xFF16202B : 0xF2FFFFFF;
    }

    private void applyTheme() {
        if (root != null) root.setBackgroundColor(colorBg());
        if (stage != null) stage.setBackgroundColor(colorBg());
        if (statusView != null) {
            statusView.setTextColor(colorText());
            statusView.setBackground(roundRect(colorChip(), colorStroke(), dp(8)));
        }
        if (hudInfo != null) {
            hudInfo.setTextColor(colorText());
            hudInfo.setBackground(roundRect(colorChip(), colorStroke(), dp(8)));
        }
        if (recordBtn != null) {
            recordBtn.setText(recording ? "停止" : "录像");
            recordBtn.setTextColor(recording ? 0xFFFF5A5A : colorText());
        }
        for (Button button : chips) {
            if (button == recordBtn && recording) continue;
            button.setTextColor(colorText());
            button.setBackground(roundRect(colorChip(), colorStroke(), dp(22)));
        }
        if (sizePanel != null) sizePanel.setBackground(roundRect(colorChip(), colorStroke(), dp(10)));
        if (errorPanel != null) errorPanel.setBackgroundColor(lightTheme ? 0xF7FFFFFF : 0xF20B0F14);
        if (errorText != null) errorText.setTextColor(colorText());
        if (opened) layoutVideo();
        updateHud();
    }

    //====================== 画面比例 ======================
    /** 自适应 = 完整显示画面（contain），满屏 = 裁切铺满（cover）。两者都不拉伸。 */
    private void layoutVideo() {
        if (stage == null || surfaceView == null) return;
        int cw = stage.getWidth();
        int ch = stage.getHeight();
        if (cw <= 0 || ch <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float scaleX = cw / (float) videoWidth;
        float scaleY = ch / (float) videoHeight;
        float scale = fillMode ? Math.max(scaleX, scaleY) : Math.min(scaleX, scaleY);
        int w = Math.max(1, Math.round(videoWidth * scale));
        int h = Math.max(1, Math.round(videoHeight * scale));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    private void updateHud() {
        if (hudInfo == null) return;
        String text = videoWidth + "×" + videoHeight + " · "
                + (videoFps > 0 ? Math.round(videoFps) + "fps" : "—") + " · " + curFormat;
        hudInfo.setText(text);
    }

    //====================== 叠层显隐 ======================
    // 现在录屏是"帧级"录制（走 UvcGlPipe，只编码视频帧），屏上的按钮不会被录进去，
    // 所以录屏期间控制条照常显示、可点；点画面可以手动藏起来，再点回来。
    private void showChrome() {
        chromeVisible = true;
        if (dock != null) dock.setVisibility(View.VISIBLE);
        if (hud != null) hud.setVisibility(View.VISIBLE);
        if (statusView != null && (errorPanel == null || errorPanel.getVisibility() != View.VISIBLE)) {
            statusView.setVisibility(View.VISIBLE);
        }
        scheduleHide();
    }

    private void hideChrome() {
        uiHandler.removeCallbacks(hideChromeTask);
        chromeVisible = false;
        if (dock != null) dock.setVisibility(View.GONE);
        if (hud != null) hud.setVisibility(View.GONE);
        if (statusView != null) statusView.setVisibility(View.GONE);
    }

    private void scheduleHide() {
        uiHandler.removeCallbacks(hideChromeTask);
        // 录屏中不自动隐藏：录屏按钮要一直能按到，用来停止
        if (opened && !recording) uiHandler.postDelayed(hideChromeTask, CHROME_TIMEOUT);
    }

    private void toast(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(UvcActivity.this, text, Toast.LENGTH_SHORT).show();
            }
        });
    }

    //====================== 分辨率选择 ======================
    private void toggleSizePanel() {
        if (sizePanel == null) return;
        if (sizePanel.getVisibility() == View.VISIBLE) {
            sizePanel.setVisibility(View.GONE);
            return;
        }
        LinearLayout rows = (LinearLayout) sizePanel.findViewById(android.R.id.list);
        if (rows == null) return;
        rows.removeAllViews();
        java.util.List<Size> list = listSizes();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("读不到这块采集卡的分辨率列表，当前 " + videoWidth + "×" + videoHeight);
            empty.setTextColor(colorText());
            empty.setTextSize(12f);
            rows.addView(empty);
        }
        for (final Size size : list) {
            String label = size.width + "×" + size.height
                    + (size.fps != null && size.fps.length > 0 ? " · " + Math.round(maxFps(size)) + "fps" : "");
            Button item = new Button(this);
            item.setText(label);
            item.setAllCaps(false);
            item.setTextSize(12f);
            item.setMinWidth(0);
            item.setMinimumWidth(0);
            item.setPadding(dp(6), dp(4), dp(6), dp(4));
            item.setBackgroundColor(Color.TRANSPARENT);
            item.setTextColor(size.width == videoWidth && size.height == videoHeight
                    ? 0xFFFF8A3D : colorText());
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applySize(size);
                }
            });
            rows.addView(item, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        sizePanel.setVisibility(View.VISIBLE);
        uiHandler.removeCallbacks(hideChromeTask);
    }

    private java.util.List<Size> listSizes() {
        java.util.List<Size> result = new java.util.ArrayList<Size>();
        if (camera == null) return result;
        try {
            java.util.List<Size> supported = camera.getSupportedSizeList();
            if (supported == null) return result;
            java.util.Set<String> seen = new java.util.HashSet<String>();
            for (Size size : supported) {
                if (size == null || size.width < 640 || size.height < 360) continue;
                if (size.type == 9999) continue; // 静态图像格式
                String key = size.width + "x" + size.height;
                if (!seen.add(key)) continue;
                result.add(size);
            }
            java.util.Collections.sort(result, new java.util.Comparator<Size>() {
                @Override
                public int compare(Size a, Size b) {
                    return b.width * b.height - a.width * a.height;
                }
            });
        } catch (Throwable ignored) {
            // 读不到就当空列表
        }
        return result;
    }

    private float maxFps(Size size) {
        float best = 0f;
        if (size != null && size.fps != null) {
            for (float value : size.fps) best = Math.max(best, value);
        }
        return best;
    }

    /** 切分辨率：先停流，重新协商尺寸，再开流，最后按新比例排版 */
    private void applySize(final Size target) {
        if (sizePanel != null) sizePanel.setVisibility(View.GONE);
        if (camera == null) return;
        setStatus("正在切换到 " + target.width + "×" + target.height + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    camera.stopPreview();
                } catch (Throwable ignored) {
                    // 没在预览时忽略
                }
                int[] formats = new int[]{UVCCamera.FRAME_FORMAT_MJPEG, UVCCamera.FRAME_FORMAT_YUYV};
                for (int format : formats) {
                    try {
                        camera.setPreviewSize(target.width, target.height, 30, 30, format, 1.0f);
                        Size actual = camera.getPreviewSize();
                        if (actual != null) {
                            curSize = actual;
                            videoWidth = actual.width;
                            videoHeight = actual.height;
                        } else {
                            videoWidth = target.width;
                            videoHeight = target.height;
                        }
                        videoFps = maxFps(curSize);
                        if (videoFps <= 0) videoFps = 30f;
                        curFormat = format == UVCCamera.FRAME_FORMAT_MJPEG ? "MJPEG" : "YUY2";
                        ok = true;
                        break;
                    } catch (Throwable ignored) {
                        // 试下一种格式
                    }
                }
                final boolean success = ok;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        layoutVideo();
                        updateHud();
                        if (success) {
                            setStatus("已切换 · " + videoWidth + "×" + videoHeight);
                            startPreview();
                            showChrome();
                        } else {
                            toast("这块采集卡打不开 " + target.width + "×" + target.height);
                            startPreview();
                        }
                    }
                });
            }
        }).start();
    }

    //====================== 截屏 ======================
    private void takeScreenshot() {
        if (!opened) {
            toast("先打开采集画面再截屏");
            return;
        }
        final int w = surfaceView.getWidth();
        final int h = surfaceView.getHeight();
        if (w <= 0 || h <= 0) {
            toast("画面还没就绪");
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(surfaceView, bitmap, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int resultCode) {
                    if (resultCode == PixelCopy.SUCCESS) {
                        saveScreenshot(bitmap);
                    } else {
                        toast("截屏失败（code=" + resultCode + "）");
                    }
                    bitmap.recycle();
                }
            }, uiHandler);
        } catch (Throwable error) {
            toast("截屏失败：" + error.getClass().getSimpleName());
        }
    }

    private void saveScreenshot(Bitmap bitmap) {
        String name = "ANFANG_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(new java.util.Date()) + ".png";
        try {
            java.io.OutputStream out;
            String where;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/安防工具箱");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new java.io.IOException("insert 返回 null");
                out = getContentResolver().openOutputStream(uri);
                where = "相册 / Pictures/安防工具箱";
            } else {
                java.io.File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                if (dir != null && !dir.exists()) dir.mkdirs();
                java.io.File file = new java.io.File(dir, name);
                out = new java.io.FileOutputStream(file);
                where = file.getAbsolutePath();
            }
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            out.flush();
            out.close();
            toast("截图已保存：" + where);
            trace("screenshot saved " + name + " " + bitmap.getWidth() + "x" + bitmap.getHeight());
        } catch (Throwable error) {
            toast("截图保存失败：" + error.getClass().getSimpleName());
            trace("screenshot FAILED " + error);
        }
    }

    //====================== 录屏（只录视频帧） ======================
    // 画面走 UvcGlPipe：采集卡 → GL 纹理 → ①屏幕 ②编码器。录的是纯视频帧，
    // 屏上按钮/HUD 不会进画面，所以录屏时按钮可以一直显示、随时能点停止。
    private void toggleRecording() {
        if (recording) {
            stopRecording();
            return;
        }
        if (!opened || glPipe == null || !glPipe.isReady()) {
            toast("画面还没出来，先等预览");
            return;
        }
        java.io.File file = newVideoFile();
        glPipe.startRecording(file, Math.round(videoFps <= 0 ? 30f : videoFps));
        recording = true;
        recordStartedAt = System.currentTimeMillis();
        recordSeconds = -1;
        updateRecordButton();
        uiHandler.removeCallbacks(recordTicker);
        uiHandler.post(recordTicker);
        showChrome();
        toast("开始录屏 · " + videoWidth + "×" + videoHeight + "，再点一次停止");
        trace("record start " + file.getName() + " " + videoWidth + "x" + videoHeight);
    }

    private java.io.File newVideoFile() {
        java.io.File dir = new java.io.File(getExternalFilesDir(null), "videos");
        if (!dir.exists()) dir.mkdirs();
        return new java.io.File(dir, "ANFANG_"
                + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(new java.util.Date()) + ".mp4");
    }

    // 录屏先写 App 私有目录（MediaMuxer 需要普通文件路径），停止后立刻搬到相册可见的
    // Movies/安防工具箱，这样系统文件管理器、相册都能直接看到，不用再翻 Android/data。
    private void publishRecording(java.io.File file, long frames) {
        String name = file.getName();
        try {
            String where;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/安防工具箱");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new java.io.IOException("insert 返回 null");
                java.io.OutputStream out = getContentResolver().openOutputStream(uri);
                copyFile(file, out);
                values.clear();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, values, null, null);
                where = "相册 / Movies/安防工具箱";
            } else {
                java.io.File dir = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "安防工具箱");
                if (!dir.exists()) dir.mkdirs();
                java.io.File target = new java.io.File(dir, name);
                copyFile(file, new java.io.FileOutputStream(target));
                where = target.getAbsolutePath();
            }
            if (!file.delete()) Log.w(TAG, "temp video not deleted: " + file.getAbsolutePath());
            toast("录屏已保存（" + frames + " 帧）到 " + where + "：" + name);
            trace("record published " + where + "/" + name + " " + frames + "f");
        } catch (Throwable error) {
            toast("录屏已存到 App 目录（写入相册失败：" + error.getClass().getSimpleName() + "）：" + file.getAbsolutePath());
            trace("record publish FAILED " + error);
        }
    }

    private void copyFile(java.io.File source, java.io.OutputStream out) throws java.io.IOException {
        java.io.InputStream in = new java.io.FileInputStream(source);
        try {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        } finally {
            in.close();
            out.flush();
            out.close();
        }
    }

    // 旧版本录屏留在 Android/data 里，用户看不到。升级后首次进预览页时搬到相册（只搬一次）。
    private void importOldRecordings() {
        final java.io.File dir = new java.io.File(getExternalFilesDir(null), "videos");
        if (!dir.isDirectory()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File[] files = dir.listFiles();
                if (files == null) return;
                int moved = 0;
                for (java.io.File file : files) {
                    if (file == null || !file.isFile() || !file.getName().endsWith(".mp4")) continue;
                    try {
                        String name = file.getName();
                        if (Build.VERSION.SDK_INT >= 29) {
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/安防工具箱");
                            values.put(MediaStore.Video.Media.IS_PENDING, 1);
                            Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                            if (uri == null) continue;
                            copyFile(file, getContentResolver().openOutputStream(uri));
                            values.clear();
                            values.put(MediaStore.Video.Media.IS_PENDING, 0);
                            getContentResolver().update(uri, values, null, null);
                        } else {
                            java.io.File target = new java.io.File(new java.io.File(
                                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "安防工具箱"), name);
                            copyFile(file, new java.io.FileOutputStream(target));
                        }
                        if (file.delete()) moved++;
                    } catch (Throwable error) {
                        Log.w(TAG, "import old video failed: " + file.getName(), error);
                    }
                }
                if (moved > 0) {
                    final int count = moved;
                    trace("record import old " + count + " -> Movies/安防工具箱");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            toast("已把之前录的 " + count + " 个视频搬到相册 Movies/安防工具箱");
                        }
                    });
                }
            }
        }, "record-import").start();
    }

    private void updateRecordButton() {
        if (recordBtn == null) return;
        if (recording) {
            long seconds = Math.max(0, recordSeconds < 0
                    ? (System.currentTimeMillis() - recordStartedAt) / 1000L : recordSeconds);
            recordBtn.setText("\u25cf " + String.format(java.util.Locale.US, "%02d:%02d",
                    seconds / 60, seconds % 60));
            recordBtn.setTextColor(0xFFFFFFFF);
            recordBtn.setBackground(roundRect(0xFFE23B3B, 0xFFE23B3B, dp(22)));
        } else {
            recordBtn.setText("\u5f55\u5c4f");
            recordBtn.setTextColor(colorText());
            recordBtn.setBackground(roundRect(colorChip(), colorStroke(), dp(22)));
        }
    }

    private void stopRecording() {
        if (!recording && (glPipe == null || !glPipe.isRecording())) return;
        recording = false;
        uiHandler.removeCallbacks(recordTicker);
        updateRecordButton();
        toast("正在保存录屏…");
        trace("record stop requested");
        if (glPipe != null) glPipe.stopRecording();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private UsbDevice pickVideoDevice() {
        UsbDevice best = null;
        for (UsbDevice item : usbManager.getDeviceList().values()) {
            boolean video = false;
            for (int i = 0; i < item.getInterfaceCount(); i++) {
                if (item.getInterface(i).getInterfaceClass() == 14) {
                    video = true;
                    break;
                }
            }
            if (video) return item;
            if (best == null && item.getDeviceClass() == 239) best = item; // 复合设备兜底
        }
        return best;
    }

    private static String describe(UsbDevice item) {
        String name = item.getProductName();
        if (name == null || name.isEmpty()) name = item.getManufacturerName();
        if (name == null || name.isEmpty()) name = "UVC 设备";
        return name + String.format(" (%04x:%04x)", item.getVendorId(), item.getProductId());
    }

    private void startCamera() {
        if (starting || opened) return;
        starting = true;
        setStatus("正在打开采集卡…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String error = null;
                boolean needPermission = false;
                try {
                    connection = usbManager.openDevice(device);
                    trace("openDevice -> " + (connection == null ? "null" : "ok"));
                    if (connection == null) {
                        needPermission = true;
                        error = "打开 USB 设备失败（系统没有放行，或设备被其它 App 占用）。";
                    } else {
                        controlBlock = new UvcControlBlock(device, connection, connection.getFileDescriptor());
                        camera = new UVCCamera();
                        camera.open(controlBlock);

                        String sizeInfo = "";
                        try {
                            sizeInfo = camera.getSupportedSize();
                        } catch (Exception ignored) {
                            // 拿不到能力列表不影响尝试固定尺寸
                        }
                        String chosen = applyPreviewSize(sizeInfo);
                        if (chosen == null) {
                            error = "这块采集卡不支持 MJPEG 1080p/720p 输出。它多半是 YUY2 采集卡，USB 2.0 带宽下只能出很低的帧率，建议换一块支持 MJPEG 的采集卡。\n\n设备报告的能力：\n"
                                    + (sizeInfo == null ? "（读不到）" : sizeInfo);
                        } else {
                            opened = true;
                            setStatus("已打开 · " + chosen);
                        }
                    }
                } catch (Throwable throwable) {
                    Log.w(TAG, "open failed", throwable);
                    trace("openDevice FAILED " + throwable.getClass().getName() + " " + throwable.getMessage());
                    if (throwable instanceof SecurityException) needPermission = true;
                    error = "打开采集卡失败：" + throwable.getClass().getSimpleName()
                            + (throwable.getMessage() == null ? "" : " · " + throwable.getMessage());
                }
                if (error != null) {
                    if (needPermission && !permissionFlowStarted) {
                        // 直连也打不开，说明系统真的没放行：转去走系统授权申请
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                hideError();
                                pendingPermission = false;
                                permissionFlowStarted = true;
                                denyCount = 0;
                                requestUsbPermission("系统没有放行 USB 设备，正在申请 USB 权限…\n请在系统弹窗里选「允许」");
                            }
                        });
                    } else {
                        showError(error);
                    }
                } else if (surfaceReady) {
                    startPreview();
                }
                starting = false;
            }
        }).start();
    }

    /** 按 1080p30 → 1080p → 720p30 顺序协商；返回实际选中的格式描述，全部失败返回 null。 */
    private String applyPreviewSize(String supported) {
        int[][] targets = new int[][]{{1920, 1080}, {1280, 720}, {960, 540}};
        int[] formats = new int[]{UVCCamera.FRAME_FORMAT_MJPEG, UVCCamera.FRAME_FORMAT_YUYV};
        for (int[] target : targets) {
            for (int format : formats) {
                try {
                    camera.setPreviewSize(target[0], target[1], 30, 30, format, 1.0f);
                    Size size = camera.getPreviewSize();
                    curSize = size;
                    videoWidth = size != null ? size.width : target[0];
                    videoHeight = size != null ? size.height : target[1];
                    videoFps = maxFps(size);
                    if (videoFps <= 0) videoFps = 30f;
                    curFormat = format == UVCCamera.FRAME_FORMAT_MJPEG ? "MJPEG" : "YUY2";
                    String label = videoWidth + "×" + videoHeight
                            + " @" + Math.round(videoFps) + "fps · " + curFormat;
                    Log.i(TAG, "preview size = " + label);
                    return label;
                } catch (Throwable ignored) {
                    // 换成下一个候选
                }
            }
        }
        return null;
    }

    /** 建（或按新分辨率重建）GL 管线：采集卡写进来的 Surface 由它提供 */
    private void ensurePipe() {
        if (glPipe != null && glPipe.isReady()
                && pipeW == videoWidth && pipeH == videoHeight) return;
        releasePipe();
        glPipe = new UvcGlPipe(videoWidth, videoHeight, pipeListener);
        pipeW = videoWidth;
        pipeH = videoHeight;
        glPipe.setScreenHolder(surfaceView.getHolder());
    }

    private void startPreview() {
        if (camera == null || !opened) return;
        try {
            ensurePipe();
            if (glPipe != null && glPipe.isReady()) {
                camera.setPreviewDisplay(glPipe.getCameraSurface());
            } else {
                // GL 起不来时退回库自带渲染：先保证能看，录屏按钮会提示不可用
                trace("gl pipe unavailable, fallback to native preview");
                camera.setPreviewDisplay(surfaceView.getHolder());
            }
            camera.startPreview();
            setStatus("采集中 · " + (device != null ? describe(device) : "UVC"));
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    layoutVideo();
                    updateHud();
                    showChrome();
                }
            });
        } catch (Throwable throwable) {
            Log.w(TAG, "start preview failed", throwable);
            showError("启动预览失败：" + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : " · " + throwable.getMessage()));
        }
    }

    private final UvcGlPipe.Listener pipeListener = new UvcGlPipe.Listener() {
        @Override
        public void onSaved(final java.io.File file, final long bytes, final long frames) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    recording = false;
                    updateRecordButton();
                    trace("record saved " + file.getAbsolutePath() + " " + bytes + "B " + frames + "f");
                    publishRecording(file, frames);
                    showChrome();
                }
            });
        }

        @Override
        public void onError(final String message) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    recording = false;
                    updateRecordButton();
                    toast(message);
                    trace("record FAILED " + message);
                    showChrome();
                }
            });
        }
    };

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (glPipe != null) glPipe.setScreenHolder(holder);
        if (opened) startPreview();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // 画面矩形变了（切满屏/自适应、转屏）：EGL 窗口面要跟着重建
        if (glPipe != null) glPipe.setScreenHolder(holder);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (glPipe != null) glPipe.clearScreen();
        if (camera != null && opened) {
            try {
                camera.stopPreview();
            } catch (Throwable ignored) {
                // 退出时设备可能已被拔出
            }
        }
    }

    /** 写到 files/uvc-debug.log，真机抓不到 logcat 时用 run-as 拉回来。 */

    private void trace(final String message) {
        try {
            java.io.File file = new java.io.File(getFilesDir(), "uvc-debug.log");
            if (file.length() > 200 * 1024) {
                java.io.File old = new java.io.File(getFilesDir(), "uvc-debug.old.log");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(file, true);
            String line = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + message + "\n";
            out.write(line.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
            // 日志写不进去不能影响主流程
        }
    }

    private void setStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                statusView.setText(text);
            }
        });
    }

    private void showError(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                errorText.setText(text);
                errorPanel.setVisibility(View.VISIBLE);
                statusView.setVisibility(View.GONE);
            }
        });
    }

    private void hideError() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                errorPanel.setVisibility(View.GONE);
                statusView.setVisibility(View.VISIBLE);
            }
        });
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(hideChromeTask);
        uiHandler.removeCallbacks(recordTicker);
        if (recording) stopRecording();
        stopPermissionPolling();
        try {
            unregisterReceiver(permissionReceiver);
        } catch (Exception ignored) {
            // 未注册成功时忽略
        }
        releaseCamera();
        releasePipe();
        super.onDestroy();
    }

    private void releasePipe() {
        if (glPipe != null) {
            glPipe.release();
            glPipe = null;
        }
    }

    private void releaseCamera() {
        opened = false;
        controlsProbed = false;
        try {
            if (camera != null) {
                camera.stopPreview();
                camera.destroy();
                camera = null;
            }
        } catch (Throwable ignored) {
            // 设备已拔出
        }
        try {
            if (controlBlock != null) {
                controlBlock.close();
                controlBlock = null;
            }
        } catch (Throwable ignored) {
            // 同上
        }
        connection = null;
    }
}
