package com.anfang.toolbox.uvc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;

import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.UVCCamera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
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
    /** 「画面调节」入口按钮（只有采集卡支持至少一项 UVC 参数时才显示） */
    private Button controlToggle;
    /** 画面调节面板（浮在画面左下角的半透明卡片） */
    private LinearLayout controlPanel;
    private LinearLayout controlRows;
    private TextView controlEmpty;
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
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#E6FFFFFF"));
        statusView.setTextSize(12f);
        statusView.setPadding(28, 28, 28, 28);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        root.addView(statusView, lp);

        errorPanel = new LinearLayout(this);
        errorPanel.setOrientation(LinearLayout.VERTICAL);
        errorPanel.setBackgroundColor(Color.parseColor("#F20B0F14"));
        errorPanel.setPadding(48, 48, 48, 48);
        errorPanel.setVisibility(View.GONE);

        errorText = new TextView(this);
        errorText.setTextColor(Color.parseColor("#E6FFFFFF"));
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
        blp.topMargin = 36;
        errorPanel.addView(buttons, blp);

        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.CENTER;
        root.addView(errorPanel, elp);

        buildControlPanel(root);

        setContentView(root);
    }

    //======================================================================================
    // 画面调节：亮度/对比度/饱和度/色调/锐度/伽马/增益/白平衡/曝光
    // 采集卡不支持的项不显示；一项都不支持时面板只给一句说明。
    //======================================================================================

    private static final int C_BRIGHTNESS = 1;
    private static final int C_CONTRAST = 2;
    private static final int C_SATURATION = 3;
    private static final int C_HUE = 4;
    private static final int C_SHARPNESS = 5;
    private static final int C_GAMMA = 6;
    private static final int C_GAIN = 7;
    private static final int C_WB = 8;
    private static final int C_EXPOSURE = 9;

    /** UVC 控制传输会在调用线程上阻塞，统一丢到单线程里串行执行，避免卡住 UI。 */
    private final java.util.concurrent.ExecutorService controlExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 一项可调的 UVC 参数 */
    private abstract class CtrlItem {
        final String name;
        final int flag;
        volatile int pending = -1;
        volatile boolean busy;

        CtrlItem(String name, int flag) {
            this.name = name;
            this.flag = flag;
        }

        abstract int read();

        abstract void apply(int value);

        abstract void reset();

        /** 拖动时值变化很快，只保留最后一次待下发的值 */
        void requestApply(final int value) {
            pending = value;
            if (busy) return;
            busy = true;
            controlExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (pending >= 0) {
                            int value = pending;
                            pending = -1;
                            try {
                                apply(value);
                            } catch (Throwable ignored) {
                                // 单项下发失败不影响其它参数
                            }
                        }
                    } finally {
                        busy = false;
                    }
                }
            });
        }
    }

    private CtrlItem item(final String name, final int flag, final int kind) {
        return new CtrlItem(name, flag) {
            @Override
            int read() {
                return readCtrl(kind);
            }

            @Override
            void apply(int value) {
                writeCtrl(kind, value);
            }

            @Override
            void reset() {
                resetCtrl(kind);
            }
        };
    }

    private int readCtrl(int kind) {
        try {
            switch (kind) {
                case C_BRIGHTNESS: return clamp100(camera.getBrightness());
                case C_CONTRAST: return clamp100(camera.getContrast());
                case C_SATURATION: return clamp100(camera.getSaturation());
                case C_HUE: return clamp100(camera.getHue());
                case C_SHARPNESS: return clamp100(camera.getSharpness());
                case C_GAMMA: return clamp100(camera.getGamma());
                case C_GAIN: return clamp100(camera.getGain());
                case C_WB: return clamp100(camera.getWhiteBlance());
                case C_EXPOSURE: return clamp100(camera.getExposure());
                default: return 50;
            }
        } catch (Throwable ignored) {
            return 50;
        }
    }

    private void writeCtrl(int kind, int value) {
        switch (kind) {
            case C_BRIGHTNESS: camera.setBrightness(value); break;
            case C_CONTRAST: camera.setContrast(value); break;
            case C_SATURATION: camera.setSaturation(value); break;
            case C_HUE: camera.setHue(value); break;
            case C_SHARPNESS: camera.setSharpness(value); break;
            case C_GAMMA: camera.setGamma(value); break;
            case C_GAIN: camera.setGain(value); break;
            case C_WB: camera.setWhiteBlance(value); break;
            case C_EXPOSURE: camera.setExposure(value); break;
            default: break;
        }
        // 回读一次：能读回刚下发的值，说明采集卡确实接受了参数，而不是「发了但没生效」
        trace("ctrl kind=" + kind + " set=" + value + " readback=" + readCtrl(kind));
    }

    private void resetCtrl(int kind) {
        switch (kind) {
            case C_BRIGHTNESS: camera.resetBrightness(); break;
            case C_CONTRAST: camera.resetContrast(); break;
            case C_SATURATION: camera.resetSaturation(); break;
            case C_HUE: camera.resetHue(); break;
            case C_SHARPNESS: camera.resetSharpness(); break;
            case C_GAMMA: camera.resetGamma(); break;
            case C_GAIN: camera.resetGain(); break;
            case C_WB: camera.resetWhiteBlance(); break;
            case C_EXPOSURE: camera.resetExposure(); break;
            default: break;
        }
    }

    private static int clamp100(int value) {
        return value < 0 ? 0 : (value > 100 ? 100 : value);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildControlPanel(FrameLayout root) {
        controlToggle = new Button(this);
        controlToggle.setText("画面调节");
        controlToggle.setVisibility(View.GONE);
        controlToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean visible = controlPanel.getVisibility() == View.VISIBLE;
                controlPanel.setVisibility(visible ? View.GONE : View.VISIBLE);
                controlToggle.setText(visible ? "画面调节" : "收起调节");
            }
        });
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM | Gravity.START;
        tlp.leftMargin = dp(12);
        tlp.bottomMargin = dp(10);
        root.addView(controlToggle, tlp);

        controlPanel = new LinearLayout(this);
        controlPanel.setOrientation(LinearLayout.VERTICAL);
        controlPanel.setBackgroundColor(Color.parseColor("#D90B0F14"));
        controlPanel.setPadding(dp(14), dp(10), dp(14), dp(10));
        controlPanel.setVisibility(View.GONE);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("画面调节");
        title.setTextColor(Color.parseColor("#E6FFFFFF"));
        title.setTextSize(13f);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button close = new Button(this);
        close.setText("收起");
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setTextColor(Color.parseColor("#FF9FB2C6"));
        close.setTextSize(12f);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlPanel.setVisibility(View.GONE);
                controlToggle.setText("画面调节");
            }
        });
        header.addView(close);
        controlPanel.addView(header);

        ScrollView scroll = new ScrollView(this);
        controlRows = new LinearLayout(this);
        controlRows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(controlRows);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                dp(300), dp(220));
        controlPanel.addView(scroll, slp);

        controlEmpty = new TextView(this);
        controlEmpty.setText("这块采集卡没有处理单元（PU），不提供亮度/对比度这类参数调节。\n"
                + "大多数 MS2109 一类的廉价 HDMI 采集卡都是这种设计，画面本身不受影响。");
        controlEmpty.setTextColor(Color.parseColor("#FFB8C4D2"));
        controlEmpty.setTextSize(12f);
        controlEmpty.setLineSpacing(4f, 1f);
        controlEmpty.setVisibility(View.GONE);
        controlPanel.addView(controlEmpty);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM | Gravity.START;
        plp.leftMargin = dp(12);
        plp.bottomMargin = dp(62);
        root.addView(controlPanel, plp);
    }

    private boolean supports(int flag) {
        try {
            return camera != null && camera.supports(flag);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 打开采集卡后探测一次：设备支持哪些 UVC 参数，就只显示哪些滑条。 */
    private void probeControls() {
        if (controlsProbed || camera == null) return;
        controlsProbed = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                long ctrl = 0;
                long proc = 0;
                try {
                    camera.updateCameraParams();
                    ctrl = camera.controlSupports();
                    proc = camera.processingSupports();
                } catch (Throwable ignored) {
                    // 读不到支持位就当全不支持
                }
                final java.util.List<CtrlItem> items = new java.util.ArrayList<CtrlItem>();
                if (supports(UVCCamera.PU_BRIGHTNESS)) items.add(item("亮度", UVCCamera.PU_BRIGHTNESS, C_BRIGHTNESS));
                if (supports(UVCCamera.PU_CONTRAST)) items.add(item("对比度", UVCCamera.PU_CONTRAST, C_CONTRAST));
                if (supports(UVCCamera.PU_SATURATION)) items.add(item("饱和度", UVCCamera.PU_SATURATION, C_SATURATION));
                if (supports(UVCCamera.PU_HUE)) items.add(item("色调", UVCCamera.PU_HUE, C_HUE));
                if (supports(UVCCamera.PU_SHARPNESS)) items.add(item("锐度", UVCCamera.PU_SHARPNESS, C_SHARPNESS));
                if (supports(UVCCamera.PU_GAMMA)) items.add(item("伽马", UVCCamera.PU_GAMMA, C_GAMMA));
                if (supports(UVCCamera.PU_GAIN)) items.add(item("增益", UVCCamera.PU_GAIN, C_GAIN));
                if (supports(UVCCamera.PU_WB_TEMP)) items.add(item("白平衡", UVCCamera.PU_WB_TEMP, C_WB));
                final boolean autoExposure = supports(UVCCamera.CTRL_AE);
                final boolean manualExposure = supports(UVCCamera.CTRL_AE_ABS);
                trace("controls ctrl=0x" + Long.toHexString(ctrl) + " proc=0x" + Long.toHexString(proc)
                        + " puItems=" + items.size() + " ae=" + autoExposure + " aeAbs=" + manualExposure);

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        applyControls(items, autoExposure, manualExposure);
                    }
                });
            }
        }).start();
    }

    private void applyControls(java.util.List<CtrlItem> items, boolean autoExposure, boolean manualExposure) {
        if (controlRows == null) return;
        controlRows.removeAllViews();
        controlToggle.setVisibility(View.VISIBLE);
        if (items.isEmpty() && !autoExposure && !manualExposure) {
            controlEmpty.setVisibility(View.VISIBLE);
            return;
        }
        controlEmpty.setVisibility(View.GONE);

        for (CtrlItem item : items) addSliderRow(item);
        if (autoExposure) addAutoExposureRow();
        if (manualExposure) addSliderRow(item("曝光", UVCCamera.CTRL_AE_ABS, C_EXPOSURE));

        final java.util.List<CtrlItem> all = items;
        Button reset = new Button(this);
        reset.setText("恢复默认");
        reset.setTextSize(12f);
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        for (CtrlItem item : all) {
                            try {
                                item.reset();
                            } catch (Throwable ignored) {
                                // 单次复位失败忽略
                            }
                        }
                    }
                });
                controlsProbed = false;
                probeControls();
                setStatus("已恢复采集卡默认画面参数");
            }
        });
        controlRows.addView(reset, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void addSliderRow(final CtrlItem item) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        boxLp.bottomMargin = dp(2);

        final TextView label = new TextView(this);
        int current = item.read();
        label.setText(item.name + "  " + current + "%");
        label.setTextColor(Color.parseColor("#E6FFFFFF"));
        label.setTextSize(12f);
        box.addView(label);

        SeekBar bar = new SeekBar(this);
        bar.setMax(100);
        bar.setProgress(current);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                label.setText(item.name + "  " + progress + "%");
                if (fromUser) item.requestApply(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(bar);
        controlRows.addView(box, boxLp);
    }

    private void addAutoExposureRow() {
        final CheckBox box = new CheckBox(this);
        box.setText("自动曝光");
        box.setTextColor(Color.parseColor("#E6FFFFFF"));
        box.setTextSize(12f);
        try {
            box.setChecked(camera.getAutoExposure());
        } catch (Throwable ignored) {
            box.setChecked(true);
        }
        box.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                final boolean auto = isChecked;
                controlExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            camera.setAutoExposure(auto);
                        } catch (Throwable ignored) {
                            // 设备不支持时忽略
                        }
                    }
                });
            }
        });
        controlRows.addView(box);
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
                            probeControls();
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
                    String label = (size != null ? size.width + "×" + size.height : target[0] + "×" + target[1])
                            + " @30fps · " + (format == UVCCamera.FRAME_FORMAT_MJPEG ? "MJPEG" : "YUY2");
                    Log.i(TAG, "preview size = " + label);
                    return label;
                } catch (Throwable ignored) {
                    // 换成下一个候选
                }
            }
        }
        return null;
    }

    private void startPreview() {
        if (camera == null || !opened) return;
        try {
            camera.setPreviewDisplay(surfaceView.getHolder());
            camera.startPreview();
            setStatus("采集中 · " + (device != null ? describe(device) : "UVC"));
        } catch (Throwable throwable) {
            Log.w(TAG, "start preview failed", throwable);
            showError("启动预览失败：" + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : " · " + throwable.getMessage()));
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (opened) startPreview();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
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
        stopPermissionPolling();
        try {
            unregisterReceiver(permissionReceiver);
        } catch (Exception ignored) {
            // 未注册成功时忽略
        }
        releaseCamera();
        super.onDestroy();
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
