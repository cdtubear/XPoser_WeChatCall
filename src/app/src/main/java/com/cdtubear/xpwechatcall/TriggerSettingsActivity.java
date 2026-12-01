package com.cdtubear.xpwechatcall;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.zgcwkj.comm.ConfigHelp;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;
import com.cdtubear.xpwechatcall.trigger.BtProtocol;
import com.cdtubear.xpwechatcall.trigger.KeepAliveHelper;
import com.cdtubear.xpwechatcall.trigger.RootShell;
import com.cdtubear.xpwechatcall.trigger.TriggerApi;
import com.cdtubear.xpwechatcall.trigger.TriggerService;
import com.cdtubear.xpwechatcall.trigger.WatchdogHelper;
import com.cdtubear.xpwechatcall.update.UpdateInfo;
import com.cdtubear.xpwechatcall.update.UpdateManager;
import com.cdtubear.xpwechatcall.voip.VoipAnnouncer;
import com.cdtubear.xpwechatcall.voip.VoipStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 设置页
 *
 * 管理 Token、TCP 8791 / BLE 遥控链路、自动解锁、看门狗与来电播报。
 * 与首页、日志同级，通过同一套底部导航切换。
 */
public class TriggerSettingsActivity extends Activity {

    private static final int REQ_PERMISSIONS = 2001;

    /** 底部导航：首页 / 日志 / 设置 */
    public static final int TAB_HOME = 0;
    public static final int TAB_LOG = 1;
    public static final int TAB_SETTINGS = 2;
    public static final String EXTRA_TAB = "extra_tab";

    /** 已连接设备列表刷新间隔 */
    private static final long DEVICE_POLL_MS = 2000;

    private Switch swUnlock;
    private Switch swWatchdog;
    private Switch swVoipAnnounce;
    private Switch swOutgoingBefore;
    private Switch swVoipSound;
    private Switch swVoipSpeaker;
    private TextView tvVoipStatus;
    private TextView tvStatus;
    private TextView tvToken;
    private TextView tvHint;
    private TextView tvKeepAlive;
    private TextView tvBtStatus;
    private TextView tvOverviewState;
    private TextView tvOverviewService;
    private TextView tvOverviewDevice;
    private TextView tvOverviewRoot;
    private TextView tvTestResult;
    private TextView tvRootResult;
    private TextView tvDiagSummary;
    private TextView tvUnsaved;
    private LinearLayout llBtDevices;
    private LinearLayout llRemoteDevices;
    private LinearLayout bottomAction;
    private TextView tvBtDevicesEmpty;
    private TextView tvRemoteDevicesEmpty;
    private TextView tvRemoteSummary;
    private TextView tvUpdateVersion;
    private TextView tvDiag;
    private TextView btnDiagExpand;
    private TextView pageTitle;
    private TextView pageSubtitle;
    private Button btnServiceToggle;
    private Button btnTest;
    private Button btnRoot;
    private Button btnSave;
    private ImageView btnBack;
    private int currentPage;
    private TextView tvUpdateStatus;
    private ProgressBar pbUpdate;
    private Button btnUpdate;

    /** 程序化更新控件时避免触发脏状态与保存逻辑 */
    private boolean syncingUi;
    private boolean keepAliveBusy;
    private boolean serviceBusy;
    private boolean testBusy;
    private boolean diagExpanded;
    /** Root / 保活状态缓存，避免总览多次执行 su */
    private boolean rootChecked;
    private boolean rootAvailable;
    private boolean batteryWhitelisted;
    private String watchdogState = "检测中";
    /** 页面是否处于前台，后台回调不弹窗 */
    private boolean resumed;

    private final Handler deviceHandler = new Handler(Looper.getMainLooper());
    private final Runnable devicePoll = new Runnable() {
        @Override
        public void run() {
            // 服务可能被通知栏、看门狗或保存动作重启，状态需要持续跟随真实运行态
            updateStatus();
            updateBtStatus();
            renderBtDevices();
            deviceHandler.postDelayed(this, DEVICE_POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LogHelp.init(new File(getFilesDir(), "logs"), ConfigHelp.isLogEnabled(this));
        setContentView(R.layout.activity_trigger);

        bindViews();
        applyInsets();
        bindBottomNav();
        bindNavigation();
        loadSettings();
        bindActions();
        registerBackHandler();
    }

    /**
     * Android 13+ 使用系统返回手势回调；旧版本保留兼容路径。
     */
    private void registerBackHandler() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::performBack);
        }
    }

    private void performBack() {
        if (currentPage != SettingsSections.OVERVIEW) {
            leaveTo(SettingsSections.OVERVIEW);
            return;
        }
        finish();
    }

    /**
     * 详情页返回或切换底部 Tab 前，处理配置页的未保存改动。
     */
    private void leaveTo(int page) {
        if (currentPage == page) {
            return;
        }
        runAfterUnsavedCheck(() -> selectPage(page));
    }

    private void runAfterUnsavedCheck(Runnable action) {
        if (!SettingsSections.isConfigPage(currentPage) || !hasUnsavedChanges()) {
            action.run();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("有未保存的改动")
            .setMessage("当前配置尚未保存。保存后会立即应用，也可以放弃本次改动。")
            .setPositiveButton("保存并应用", (dialog, which) -> {
                saveAndApply();
                if (!hasUnsavedChanges()) {
                    action.run();
                }
            })
            .setNegativeButton("放弃改动", (dialog, which) -> {
                discardConfigChanges();
                action.run();
            })
            .setNeutralButton("继续编辑", null)
            .show();
    }

    /**
     * 放弃暂存后把表单恢复到已持久化的配置，避免下次进入仍看到旧改动。
     */
    private void discardConfigChanges() {
        syncingUi = true;
        swUnlock.setChecked(TriggerContract.autoUnlock(this));
        swVoipAnnounce.setChecked(TriggerContract.voipAnnounce(this));
        swOutgoingBefore.setChecked(TriggerContract.outgoingAnnounceBeforeCall(this));
        swVoipSound.setChecked(TriggerContract.voipSound(this));
        swVoipSpeaker.setChecked(TriggerContract.voipSpeaker(this));
        syncingUi = false;
        updateDirtyState();
        renderVoipStatus();
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        performBack();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // 通知栏「停止」会直接关闭开关，回到页面时同步一次；
        // 配置页有暂存改动时保留表单，避免系统设置往返丢失输入。
        var preserveDraft = SettingsSections.isConfigPage(currentPage)
            && hasUnsavedChanges();
        if (!preserveDraft) {
            syncingUi = true;
            swUnlock.setChecked(TriggerContract.autoUnlock(this));
            swVoipAnnounce.setChecked(TriggerContract.voipAnnounce(this));
            swOutgoingBefore.setChecked(TriggerContract.outgoingAnnounceBeforeCall(this));
            swVoipSound.setChecked(TriggerContract.voipSound(this));
            swVoipSpeaker.setChecked(TriggerContract.voipSpeaker(this));
            syncingUi = false;
        }
        updateStatus();
        updateBtStatus();
        renderBtDevices();
        refreshKeepAliveAsync();
        renderUpdateState();
        renderVoipStatus();
        renderDiagnostics();
        updateDirtyState();
        // 已连接设备详情需要实时刷新
        deviceHandler.removeCallbacks(devicePoll);
        deviceHandler.postDelayed(devicePoll, DEVICE_POLL_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        deviceHandler.removeCallbacks(devicePoll);
    }

    private void bindViews() {
        swUnlock = findViewById(R.id.sw_unlock);
        swWatchdog = findViewById(R.id.sw_watchdog);
        swVoipAnnounce = findViewById(R.id.sw_voip_announce);
        swOutgoingBefore = findViewById(R.id.sw_outgoing_before);
        swVoipSound = findViewById(R.id.sw_voip_sound);
        swVoipSpeaker = findViewById(R.id.sw_voip_speaker);
        tvVoipStatus = findViewById(R.id.tv_voip_status);
        tvStatus = findViewById(R.id.tv_status);
        tvToken = findViewById(R.id.tv_token);
        tvHint = findViewById(R.id.tv_hint);
        tvKeepAlive = findViewById(R.id.tv_keepalive);
        tvBtStatus = findViewById(R.id.tv_bt_status);
        tvOverviewState = findViewById(R.id.tv_overview_state);
        tvOverviewService = findViewById(R.id.tv_overview_service);
        tvOverviewDevice = findViewById(R.id.tv_overview_device);
        tvOverviewRoot = findViewById(R.id.tv_overview_root);
        tvTestResult = findViewById(R.id.tv_test_result);
        tvRootResult = findViewById(R.id.tv_root_result);
        tvDiagSummary = findViewById(R.id.tv_diag_summary);
        tvUnsaved = findViewById(R.id.tv_unsaved);
        llBtDevices = findViewById(R.id.ll_bt_devices);
        llRemoteDevices = findViewById(R.id.ll_remote_devices);
        bottomAction = findViewById(R.id.bottom_action);
        tvBtDevicesEmpty = findViewById(R.id.tv_bt_devices_empty);
        tvRemoteDevicesEmpty = findViewById(R.id.tv_remote_devices_empty);
        tvRemoteSummary = findViewById(R.id.tv_remote_summary);
        tvUpdateVersion = findViewById(R.id.tv_update_version);
        tvDiag = findViewById(R.id.tv_diag);
        btnDiagExpand = findViewById(R.id.btn_diag_expand);
        pageTitle = findViewById(R.id.page_title);
        pageSubtitle = findViewById(R.id.page_subtitle);
        btnServiceToggle = findViewById(R.id.btn_service_toggle);
        btnTest = findViewById(R.id.btn_test);
        btnRoot = findViewById(R.id.btn_root);
        btnSave = findViewById(R.id.btn_save);
        btnBack = findViewById(R.id.btn_back);
        tvUpdateStatus = findViewById(R.id.tv_update_status);
        pbUpdate = findViewById(R.id.pb_update);
        btnUpdate = findViewById(R.id.btn_update);
    }

    /**
     * 设置总览的四个入口，进入后只显示对应分组详情。
     */
    private void bindNavigation() {
        var rows = SettingsSections.ROWS;
        for (var i = 0; i < rows.length; i++) {
            final var index = i;
            findViewById(rows[i]).setOnClickListener(v ->
                selectPage(SettingsSections.pageForRowIndex(index)));
        }
        btnBack.setOnClickListener(v -> leaveTo(SettingsSections.OVERVIEW));
        selectPage(SettingsSections.OVERVIEW);
    }

    private void selectPage(int page) {
        if (page < 0 || page >= SettingsSections.PAGES.length) {
            return;
        }
        currentPage = page;
        for (var group : SettingsSections.PAGES) {
            for (var id : group) {
                findViewById(id).setVisibility(View.GONE);
            }
        }
        for (var id : SettingsSections.PAGES[page]) {
            findViewById(id).setVisibility(View.VISIBLE);
        }
        pageTitle.setText(SettingsSections.TITLES[page]);
        pageSubtitle.setText(SettingsSections.SUBTITLES[page]);
        btnBack.setVisibility(page == SettingsSections.OVERVIEW ? View.GONE : View.VISIBLE);
        // 详情页标题较长，顶部状态胶囊只在总览显示；详情页的状态在“服务状态”卡片里
        tvStatus.setVisibility(page == SettingsSections.OVERVIEW ? View.VISIBLE : View.GONE);
        var scroll = findViewById(R.id.scroll);
        if (scroll != null) {
            scroll.scrollTo(0, 0);
        }
        bottomAction.setVisibility(SettingsSections.isConfigPage(page)
            ? View.VISIBLE : View.GONE);
        updateDirtyState();
        updateOverview();
        if (page == SettingsSections.DEVICE) {
            renderDiagnostics();
        }
    }

    private void bindBottomNav() {
        findViewById(R.id.tab_home).setOnClickListener(v -> openMain(MainActivity.TAB_HOME));
        findViewById(R.id.tab_log).setOnClickListener(v -> openMain(MainActivity.TAB_LOG));
        // 已经在设置页：详情回到总览，总览回到顶部
        findViewById(R.id.tab_settings).setOnClickListener(v -> {
            if (currentPage != SettingsSections.OVERVIEW) {
                leaveTo(SettingsSections.OVERVIEW);
                return;
            }
            var scroll = findViewById(R.id.scroll);
            if (scroll != null) {
                scroll.scrollTo(0, 0);
            }
        });
        applyNavState();
    }

    private void openMain(int tab) {
        runAfterUnsavedCheck(() -> openMainNow(tab));
    }

    private void openMainNow(int tab) {
        var intent = new Intent(this, MainActivity.class);
        intent.putExtra(MainActivity.EXTRA_TAB, tab);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private void applyNavState() {
        var primary = getResources().getColor(R.color.primary);
        var secondary = getResources().getColor(R.color.text_secondary);
        var primaryList = ColorStateList.valueOf(primary);
        var secondaryList = ColorStateList.valueOf(secondary);
        findViewById(R.id.tab_home).setSelected(false);
        findViewById(R.id.tab_log).setSelected(false);
        findViewById(R.id.tab_settings).setSelected(true);
        ((TextView) findViewById(R.id.tab_home_text)).setTextColor(secondary);
        ((TextView) findViewById(R.id.tab_log_text)).setTextColor(secondary);
        ((TextView) findViewById(R.id.tab_settings_text)).setTextColor(primary);
        ((ImageView) findViewById(R.id.tab_home_icon)).setImageTintList(secondaryList);
        ((ImageView) findViewById(R.id.tab_log_icon)).setImageTintList(secondaryList);
        ((ImageView) findViewById(R.id.tab_settings_icon)).setImageTintList(primaryList);
    }

    /**
     * targetSdk 36 强制 edge-to-edge，标题栏与底部导航延伸到系统栏下方
     */
    private void applyInsets() {
        var root = findViewById(R.id.root);
        var spacer = findViewById(R.id.status_bar_spacer);
        var titleBar = findViewById(R.id.title_bar);
        var scroll = findViewById(R.id.scroll);
        var tabBar = findViewById(R.id.tab_bar);
        var tabHeight = getResources().getDimensionPixelSize(R.dimen.tab_bar_height);
        var titlePaddingStart = titleBar.getPaddingStart();
        var titlePaddingEnd = titleBar.getPaddingEnd();
        var titlePaddingTop = titleBar.getPaddingTop();
        var titlePaddingBottom = titleBar.getPaddingBottom();
        var tabPaddingStart = tabBar.getPaddingStart();
        var tabPaddingEnd = tabBar.getPaddingEnd();
        var tabPaddingTop = tabBar.getPaddingTop();
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            var spacerParams = spacer.getLayoutParams();
            spacerParams.height = bars.top;
            spacer.setLayoutParams(spacerParams);
            titleBar.setPaddingRelative(titlePaddingStart + bars.left, titlePaddingTop,
                titlePaddingEnd + bars.right, titlePaddingBottom);
            scroll.setPadding(bars.left, 0, bars.right, 0);
            tabBar.setPadding(tabPaddingStart + bars.left, tabPaddingTop,
                tabPaddingEnd + bars.right, bars.bottom + 6);
            var tabParams = tabBar.getLayoutParams();
            tabParams.height = tabHeight + bars.bottom;
            tabBar.setLayoutParams(tabParams);
            return insets;
        });
    }

    private void loadSettings() {
        swUnlock.setChecked(TriggerContract.autoUnlock(this));
        swVoipAnnounce.setChecked(TriggerContract.voipAnnounce(this));
        swOutgoingBefore.setChecked(TriggerContract.outgoingAnnounceBeforeCall(this));
        swVoipSound.setChecked(TriggerContract.voipSound(this));
        swVoipSpeaker.setChecked(TriggerContract.voipSpeaker(this));
        tvToken.setText(TriggerContract.token(this));
        tvOverviewDevice.setText(Build.MODEL + " · Android " + Build.VERSION.RELEASE);
        updateStatus();
        updateBtStatus();
        renderBtDevices();
        renderVoipStatus();
        updateHint();
        updateDirtyState();
    }

    private void bindActions() {
        btnServiceToggle.setOnClickListener(v -> toggleService());
        btnTest.setOnClickListener(v -> testStatus());
        btnRoot.setOnClickListener(v -> checkRoot());
        btnSave.setOnClickListener(v -> saveAndApply());
        findViewById(R.id.btn_copy_token).setOnClickListener(v -> copyToken());
        findViewById(R.id.btn_reset_token).setOnClickListener(v -> confirmResetToken());
        findViewById(R.id.btn_hint_toggle).setOnClickListener(v -> {
            var show = tvHint.getVisibility() != View.VISIBLE;
            tvHint.setVisibility(show ? View.VISIBLE : View.GONE);
            ((TextView) findViewById(R.id.tv_hint_toggle_state))
                .setText(show ? "收起" : "展开");
        });
        findViewById(R.id.btn_battery).setOnClickListener(v -> requestBatteryWhitelist());
        findViewById(R.id.btn_autostart).setOnClickListener(v ->
            KeepAliveHelper.openAutoStartSettings(this));
        findViewById(R.id.btn_bt_uuid).setOnClickListener(v -> copyBluetoothUuids());
        findViewById(R.id.btn_bt_help).setOnClickListener(v -> showBluetoothHelp());
        btnUpdate.setOnClickListener(v -> onUpdateClicked());
        findViewById(R.id.btn_diag_refresh).setOnClickListener(v -> renderDiagnostics());
        findViewById(R.id.btn_diag_copy).setOnClickListener(v -> {
            var text = tvDiag == null ? "" : String.valueOf(tvDiag.getText());
            var manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null && !text.isEmpty()) {
                manager.setPrimaryClip(ClipData.newPlainText("XpWeChatCall diag", text));
                toast("诊断信息已复制");
            }
        });
        btnDiagExpand.setOnClickListener(v -> {
            diagExpanded = !diagExpanded;
            tvDiag.setVisibility(diagExpanded ? View.VISIBLE : View.GONE);
            btnDiagExpand.setText(diagExpanded ? "原始诊断（收起）" : "原始诊断（展开）");
            btnDiagExpand.setContentDescription(diagExpanded
                ? "收起原始诊断" : "展开原始诊断");
        });
        findViewById(R.id.btn_update_page).setOnClickListener(v ->
            UpdateManager.openReleasesPage(this));
        findViewById(R.id.btn_voip_test).setOnClickListener(v -> {
            if (!TriggerContract.voipAnnounce(this)) {
                toast("请先保存并应用来电播报设置");
                return;
            }
            if (!TriggerContract.voipSound(this)) {
                toast("声音总开关已关闭，请先打开并保存");
                return;
            }
            VoipAnnouncer.preview(this);
            toast("正在试听播报");
        });

        // 配置开关只改变当前表单；保存并应用后一次写入，避免即时保存与底部保存混用。
        swUnlock.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                updateDirtyState();
            }
        });
        swVoipAnnounce.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                updateDirtyState();
            }
        });
        swOutgoingBefore.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                updateDirtyState();
            }
        });
        swVoipSound.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                updateDirtyState();
            }
        });
        swVoipSpeaker.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                updateDirtyState();
            }
        });
        // 看门狗是安装/卸载操作，不是配置项，保持立即执行。
        swWatchdog.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!syncingUi) {
                toggleWatchdog(isChecked);
            }
        });
    }

    /**
     * 配置页统一暂存：按钮只反映“有未保存改动”，不再即时写配置。
     */
    private void updateDirtyState() {
        if (btnSave == null || bottomAction == null) {
            return;
        }
        var dirty = hasUnsavedChanges();
        var visible = SettingsSections.isConfigPage(currentPage);
        bottomAction.setVisibility(visible ? View.VISIBLE : View.GONE);
        btnSave.setEnabled(visible && dirty && !serviceBusy);
        btnSave.setText(dirty ? R.string.settings_save_apply : R.string.settings_saved);
        tvUnsaved.setVisibility(visible && dirty ? View.VISIBLE : View.GONE);
    }

    private boolean hasUnsavedChanges() {
        return swUnlock.isChecked() != TriggerContract.autoUnlock(this)
            || swVoipAnnounce.isChecked() != TriggerContract.voipAnnounce(this)
            || swOutgoingBefore.isChecked() != TriggerContract.outgoingAnnounceBeforeCall(this)
            || swVoipSound.isChecked() != TriggerContract.voipSound(this)
            || swVoipSpeaker.isChecked() != TriggerContract.voipSpeaker(this);
    }


    private void copyToken() {
        var manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText("XpWeChatCall Token",
                TriggerContract.token(this)));
            toast("Token 已复制");
        }
    }

    private void confirmResetToken() {
        new AlertDialog.Builder(this)
            .setTitle("重置 Token")
            .setMessage("重置后设备上的旧 Token 会立即失效，需要在设备网页重新填写。")
            .setPositiveButton("重置", (dialog, which) -> {
                TriggerContract.prefs(this).edit()
                    .putString(TriggerContract.K_TOKEN, TriggerContract.newToken())
                    .commit();
                tvToken.setText(TriggerContract.token(this));
                toast("Token 已重置");
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /**
     * 总览上的服务操作：启动/停止是命令，不使用配置脏状态。
     */
    private void toggleService() {
        if (serviceBusy) {
            return;
        }
        var active = TriggerContract.isEnabled(this);
        if (active) {
            setServiceBusy(true);
            TriggerContract.setEnabled(this, false);
            TriggerService.stop(this);
            updateStatus();
            updateDirtyState();
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                setServiceBusy(false);
                updateStatus();
                updateBtStatus();
            }, 400);
            toast("服务已停止");
            return;
        }

        setServiceBusy(true);
        TriggerContract.setEnabled(this, true);
        // 新设计 BLE 与遥控服务同开关，始终随服务启动。
        requestRuntimePermissions(true);
        ensureKeepAliveOnEnable();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                TriggerService.start(this);
            } catch (Throwable e) {
                toast("启动服务失败: " + e.getMessage());
            }
        }, 500);
        updateStatus();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            setServiceBusy(false);
            updateStatus();
            updateBtStatus();
        }, 1200);
        toast("正在启动服务");
    }

    private void saveAndApply(String successMessage) {
        // 服务启停是操作，配置表单只负责持久化当前值。
        var enabled = TriggerContract.isEnabled(this);
        TriggerContract.prefs(this).edit()
            .putBoolean(TriggerContract.K_AUTO_UNLOCK, swUnlock.isChecked())
            .putBoolean(TriggerContract.K_VOIP_ANNOUNCE, swVoipAnnounce.isChecked())
            .putBoolean(TriggerContract.K_OUTGOING_ANNOUNCE_BEFORE, swOutgoingBefore.isChecked())
            .putBoolean(TriggerContract.K_VOIP_SOUND, swVoipSound.isChecked())
            .putBoolean(TriggerContract.K_VOIP_SPEAKER, swVoipSpeaker.isChecked())
            .commit();

        // 重启服务，让自动解锁/播报配置立即生效。
        TriggerService.stop(this);
        if (enabled) {
            requestRuntimePermissions(true);
            if (hasBluetoothPermissions() && !isBluetoothOn()) {
                toast("请先打开系统蓝牙，开启后服务会自动广播");
            }
            ensureKeepAliveOnEnable();
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    TriggerService.start(this);
                } catch (Throwable e) {
                    toast("启动服务失败: " + e.getMessage());
                }
            }, 500);
        }
        if (!swVoipAnnounce.isChecked()) {
            VoipAnnouncer.stop(this);
        }
        if (!swVoipSound.isChecked()) {
            VoipAnnouncer.silence(this);
        }
        VoipAnnouncer.applySoundMode(this, swVoipSound.isChecked());
        if (!swOutgoingBefore.isChecked()) {
            VoipAnnouncer.stop(this);
        }
        updateHint();
        updateDirtyState();
        renderVoipStatus();
        updateStatus();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            updateStatus();
            updateBtStatus();
        }, 1200);
        toast(successMessage);
    }

    private void saveAndApply() {
        saveAndApply("已保存");
    }

    private void setServiceBusy(boolean busy) {
        serviceBusy = busy;
        if (btnServiceToggle != null) {
            btnServiceToggle.setEnabled(!busy);
            if (busy) {
                btnServiceToggle.setText("处理中…");
            } else {
                updateServiceButton();
            }
        }
        if (btnTest != null) {
            btnTest.setEnabled(!busy && !testBusy);
        }
        updateDirtyState();
    }


    /**
     * 开启遥控总开关时顺带申请保活：root 静默加白名单；看门狗按开关状态安装
     */
    private void ensureKeepAliveOnEnable() {
        final var wantWatchdog = swWatchdog.isChecked();
        new Thread(() -> {
            if (RootShell.hasRoot(this)) {
                KeepAliveHelper.applyBatteryWhitelistWithRoot(this);
                if (wantWatchdog && !WatchdogHelper.isInstalled(this)) {
                    WatchdogHelper.install(this);
                }
            }
            runOnUiThread(this::refreshKeepAliveAsync);
        }, "xp-keepalive-apply").start();
    }

    private void requestBatteryWhitelist() {
        if (KeepAliveHelper.isIgnoringBatteryOptimizations(this)) {
            toast("已在电池优化白名单");
            return;
        }
        setKeepAliveBusy(true);
        new Thread(() -> {
            var ok = KeepAliveHelper.applyBatteryWhitelistWithRoot(this);
            runOnUiThread(() -> {
                setKeepAliveBusy(false);
                if (ok) {
                    toast("已加入电池优化白名单");
                    refreshKeepAliveAsync();
                } else {
                    // 非 root 或命令失败时，回退到系统弹窗
                    KeepAliveHelper.requestIgnoreBatteryOptimizations(this);
                }
            });
        }, "xp-battery-whitelist").start();
    }

    private void toggleWatchdog(boolean enable) {
        setKeepAliveBusy(true);
        new Thread(() -> {
            String message;
            boolean success;
            if (enable) {
                if (!WatchdogHelper.isSupported(this)) {
                    success = false;
                    message = "需要 root，以及 Magisk / KernelSU / APatch 的 /data/adb";
                } else {
                    // 后台启动前台服务需要绕过 Android 12+ 限制，先加入电池白名单
                    KeepAliveHelper.applyBatteryWhitelistWithRoot(this);
                    success = WatchdogHelper.install(this);
                    message = success ? "root 看门狗已安装" : "看门狗安装失败，请检查 root 授权";
                }
            } else {
                success = WatchdogHelper.uninstall(this);
                message = success ? "root 看门狗已移除" : "看门狗移除失败";
            }
            final var ok = success;
            runOnUiThread(() -> {
                setKeepAliveBusy(false);
                toast(message);
                if (!ok) {
                    syncingUi = true;
                    swWatchdog.setChecked(!enable);
                    syncingUi = false;
                }
                refreshKeepAliveAsync();
            });
        }, "xp-watchdog-toggle").start();
    }

    private void setKeepAliveBusy(boolean busy) {
        keepAliveBusy = busy;
        swWatchdog.setEnabled(!busy);
        findViewById(R.id.btn_battery).setEnabled(!busy);
        findViewById(R.id.btn_autostart).setEnabled(!busy);
        if (btnRoot != null) {
            btnRoot.setEnabled(!busy && !testBusy);
        }
    }

    /**
     * 后台读取 root / 看门狗 / 电池白名单状态，避免主线程执行 su
     */
    private void refreshKeepAliveAsync() {
        new Thread(() -> {
            var root = RootShell.hasRoot(this);
            var supported = root && WatchdogHelper.isSupported(this);
            var installed = supported && WatchdogHelper.isInstalled(this);
            var running = installed && WatchdogHelper.isRunning(this);
            var battery = KeepAliveHelper.isIgnoringBatteryOptimizations(this);
            runOnUiThread(() -> {
                syncingUi = true;
                swWatchdog.setChecked(installed);
                syncingUi = false;
                swWatchdog.setEnabled(!keepAliveBusy);
                rootChecked = true;
                rootAvailable = root;
                batteryWhitelisted = battery;

                String watchdog;
                if (!root) {
                    watchdog = "需要 root";
                } else if (!supported) {
                    watchdog = "不支持 /data/adb";
                } else if (!installed) {
                    watchdog = "未安装";
                } else {
                    watchdog = running ? "运行中" : "已安装，等待下次检查";
                }
                watchdogState = watchdog;
                tvKeepAlive.setText("root: " + (root ? "已授权" : "未授权")
                    + "\n看门狗: " + watchdog
                    + "\n电池白名单: " + (battery ? "已加入" : "未加入"));
                updateStatus();
            });
        }, "xp-keepalive-status").start();
    }

    /**
     * 一次性申请前台服务所需的运行时权限
     *
     * 通知权限与蓝牙权限分开请求时，第二次请求可能在第一次弹窗期间被系统忽略，
     * 因此合并成一次 requestPermissions。
     */
    private void requestRuntimePermissions(boolean includeBluetooth) {
        var missing = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (includeBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            }
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private boolean isBluetoothOn() {
        try {
            var manager = (android.bluetooth.BluetoothManager)
                getSystemService(Context.BLUETOOTH_SERVICE);
            var adapter = manager == null ? null : manager.getAdapter();
            return adapter != null && adapter.isEnabled();
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean hasBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) {
            return;
        }
        // 通知权限被拒不影响服务运行；蓝牙权限缺失时 TCP 仍可用，但 BLE 兜底不可用
        if (!hasBluetoothPermissions()) {
            toast("未授予蓝牙权限，BLE 兜底不可用");
        } else if (TriggerContract.isEnabled(this)) {
            if (!isBluetoothOn()) {
                toast("蓝牙未打开，打开后服务会自动广播");
            }
            try {
                TriggerService.start(this);
            } catch (Throwable e) {
                toast("启动服务失败: " + e.getMessage());
            }
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            updateStatus();
            updateBtStatus();
        }, 1200);
    }

    private void copyBluetoothUuids() {
        var text = "Service: " + BtProtocol.SERVICE_UUID
            + "\nRX (write): " + BtProtocol.RX_UUID
            + "\nTX (notify): " + BtProtocol.TX_UUID;
        var manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText("XpWeChatCall BLE UUID", text));
            toast("BLE UUID 已复制");
        }
    }

    private void showBluetoothHelp() {
        var text = "Service\n" + BtProtocol.SERVICE_UUID
            + "\n\nRX（设备写入）\n" + BtProtocol.RX_UUID
            + "\n\nTX（设备订阅 Notify）\n" + BtProtocol.TX_UUID
            + "\n\nBLE 是遥控 TCP 8791 的兜底链路，不再单独使用 action 指令：\n"
            + "hello → ready（鉴权与设备绑定）\n"
            + "act（按键意图，带 sess/seq）→ ack / res\n"
            + "state（手机状态事件，双发到 TCP 与 BLE）\n\n"
            + "设备只发意图、不持有 call_id；手机是唯一状态源。\n"
            + "超过 MTU 时按 @序号/总数:内容 分片。";
        showDialog("遥控与 BLE 协议", text);
    }

    /**
     * 测试连接不再弹出原始 JSON：结果写回总览卡片，保持上下文。
     */
    private void testStatus() {
        if (testBusy) {
            return;
        }
        setTestBusy(true);
        new Thread(() -> {
            try {
                var json = TriggerApi.health(this);
                var tcp = json.optBoolean("tcp_connected");
                var bt = json.optBoolean("bt_running");
                var running = json.optBoolean("service_running");
                var ok = json.has("ok");
                var text = new StringBuilder();
                if (!running) {
                    text.append("服务未运行 · 请先启动服务");
                    ok = false;
                } else {
                    text.append(ok ? "连接正常" : "连接异常");
                    text.append(" · ").append(tcp ? "TCP 已连接" : "TCP 等待");
                    text.append(bt ? " · BLE 已就绪" : " · BLE 启动中");
                    if (!ok) {
                        text.append(" · ").append(json.optString("error", "未返回健康状态"));
                    }
                }
                final var message = text.toString();
                final var success = ok;
                runOnUiThread(() -> {
                    setTestBusy(false);
                    renderTestResult(message, success);
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    setTestBusy(false);
                    renderTestResult("连接失败 · " + e.getMessage(), false);
                });
            }
        }, "xp-trigger-health").start();
    }

    private void setTestBusy(boolean busy) {
        testBusy = busy;
        if (btnTest != null) {
            btnTest.setEnabled(!busy && !serviceBusy);
            btnTest.setText(busy ? "测试中…" : getString(R.string.settings_test_start));
        }
        if (btnRoot != null) {
            btnRoot.setEnabled(!busy && !keepAliveBusy);
        }
    }

    private void renderTestResult(String text, boolean ok) {
        if (tvTestResult == null) {
            return;
        }
        tvTestResult.setVisibility(View.VISIBLE);
        tvTestResult.setText(text);
        tvTestResult.setTextColor(getColor(ok ? R.color.primary : R.color.danger));
    }

    /**
     * Root 检测只做一次内联反馈，不再 toast 后再弹服务状态。
     */
    private void checkRoot() {
        if (testBusy) {
            return;
        }
        setTestBusy(true);
        new Thread(() -> {
            var granted = RootShell.hasRoot(this);
            var battery = KeepAliveHelper.isIgnoringBatteryOptimizations(this);
            runOnUiThread(() -> {
                setTestBusy(false);
                rootChecked = true;
                rootAvailable = granted;
                batteryWhitelisted = battery;
                if (tvOverviewRoot != null) {
                    tvOverviewRoot.setText(granted ? "Root 已授权" : "Root 未授权");
                    tvOverviewRoot.setTextColor(getColor(
                        granted ? R.color.primary : R.color.danger));
                }
                renderTestResult(granted
                    ? "Root 已授权 · 电池白名单" + (battery ? "已加入" : "未加入")
                    : "Root 未授权 · 可手动授予或使用保活页的系统入口", granted);
                if (tvRootResult != null) {
                    tvRootResult.setVisibility(View.VISIBLE);
                    tvRootResult.setText(granted ? "Root 已授权" : "Root 未授权");
                    tvRootResult.setTextColor(getColor(
                        granted ? R.color.primary : R.color.danger));
                }
                updateOverview();
            });
        }, "xp-trigger-root").start();
    }

    private void updateStatus() {
        var enabled = TriggerContract.isEnabled(this);
        if (!enabled) {
            tvStatus.setText("已停止");
            updateOverview();
            return;
        }
        var remote = TriggerService.remoteStatus();
        var text = new StringBuilder();
        text.append("TCP ").append(remote.optInt("tcp_count", 0)).append("/4");
        text.append(" · BLE ");
        if (TriggerService.isBluetoothAdvertising()) {
            text.append("广播中");
        } else if (TriggerService.isBluetoothRunning()) {
            text.append("已启动");
        } else {
            text.append("启动中/失败");
        }
        tvStatus.setText(text.toString());
        renderRemoteDevices(remote);
        updateOverview();
    }

    /**
     * 渲染多设备列表：TCP + BLE 已由手机按 uid 合并，一台设备只出现一行。
     */
    private void renderRemoteDevices(JSONObject remote) {
        if (llRemoteDevices == null || tvRemoteDevicesEmpty == null) {
            return;
        }
        var session = remote == null ? null : remote.optJSONObject("session");
        var array = session == null ? null : session.optJSONArray("devices");
        var count = array == null ? 0 : array.length();
        var deviceCount = session == null ? 0 : session.optInt("device_count", count);

        if (tvRemoteSummary != null) {
            tvRemoteSummary.setVisibility(deviceCount == 0 ? View.GONE : View.VISIBLE);
            var primaryName = session == null ? "" : session.optString("primary_name", "");
            var primaryOnline = session != null && session.optBoolean("primary_online");
            var summary = new StringBuilder();
            if (deviceCount > 0) {
                summary.append("主控：")
                    .append(primaryName.isEmpty() ? "未指定" : primaryName)
                    .append(primaryOnline ? "（在线）" : "（离线）")
                    .append(" · 设备 ").append(deviceCount).append("/4");
                if (session != null) {
                    summary.append(" · TCP ").append(session.optInt("tcp_ready", 0))
                        .append(" · BLE ").append(session.optInt("ble_ready", 0));
                }
            }
            if (session != null && !primaryOnline
                && session.optLong("primary_offline_ms", -1) >= 5 * 60_000L) {
                summary.append("\n主控离线超过 5 分钟，保持只读，请手动切换");
            }
            tvRemoteSummary.setText(summary.toString());
        }

        tvRemoteDevicesEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        llRemoteDevices.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        if (llRemoteDevices.getChildCount() != count) {
            llRemoteDevices.removeAllViews();
            for (var i = 0; i < count; i++) {
                llRemoteDevices.addView(LayoutInflater.from(this)
                    .inflate(R.layout.item_remote_device, llRemoteDevices, false));
            }
        }
        for (var i = 0; i < count; i++) {
            var item = array.optJSONObject(i);
            if (item != null) {
                bindRemoteDevice(llRemoteDevices.getChildAt(i), item);
            }
        }
    }

    private void bindRemoteDevice(View row, JSONObject device) {
        if (row == null || device == null) {
            return;
        }
        var uid = device.optString("uid", "");
        var name = device.optString("name", "");
        var tail = device.optString("uid_tail", "");
        var fw = device.optString("fw", "");
        var boot = device.optLong("boot", 0);
        var online = device.optBoolean("online", false);
        var primary = device.optBoolean("primary", false);
        var legacy = device.optBoolean("legacy", false);
        var connectedSeconds = device.optLong("connected_ms", 0) / 1000L;

        var tvName = (TextView) row.findViewById(R.id.tv_remote_device_name);
        var tvRole = (TextView) row.findViewById(R.id.tv_remote_device_role);
        var tvMeta = (TextView) row.findViewById(R.id.tv_remote_device_meta);
        var tvLinks = (TextView) row.findViewById(R.id.tv_remote_device_links);
        var tvHint = (TextView) row.findViewById(R.id.tv_remote_device_hint);
        var btnPrimary = (Button) row.findViewById(R.id.btn_remote_set_primary);

        tvName.setText((name.isEmpty() ? "未命名设备" : name)
            + (online ? "" : "（离线）"));
        tvRole.setText(primary ? "主控" : "只读");
        tvRole.setBackgroundResource(primary
            ? R.drawable.bg_pill_primary : R.drawable.bg_pill_neutral);
        tvRole.setTextColor(getColor(primary ? R.color.primary : R.color.text_hint));

        tvMeta.setText("uid …" + tail + " · " + (fw.isEmpty() ? "固件未知" : "固件 " + fw)
            + " · boot " + boot + (legacy ? " · 旧固件" : ""));

        var links = new StringBuilder();
        var linkArray = device.optJSONArray("links");
        var tcpCount = 0;
        var bleCount = 0;
        if (linkArray != null) {
            for (var i = 0; i < linkArray.length(); i++) {
                var link = linkArray.optJSONObject(i);
                if (link == null) {
                    continue;
                }
                var via = link.optString("via", "");
                var ready = link.optBoolean("ready", false);
                if (!ready) {
                    continue;
                }
                if ("tcp".equals(via)) {
                    tcpCount++;
                } else {
                    bleCount++;
                }
                if (links.length() > 0) {
                    links.append(" · ");
                }
                links.append(via.toUpperCase()).append(" 在线");
                var peer = link.optString("peer", "");
                if (!peer.isEmpty()) {
                    links.append(" ").append(peer);
                }
            }
        }
        if (links.length() == 0) {
            links.append("无活动链路");
        }
        tvLinks.setText(links + " · 连接 " + duration(connectedSeconds));

        if (primary) {
            tvHint.setText(online ? "当前主控，可控制手机" : "主控离线，保持只读");
            btnPrimary.setVisibility(View.GONE);
        } else if (!online) {
            tvHint.setText("已离线，仅保留记录");
            btnPrimary.setVisibility(View.GONE);
        } else {
            tvHint.setText("只读；切换后此设备才能操作");
            btnPrimary.setVisibility(View.VISIBLE);
            btnPrimary.setText("设为主控");
            btnPrimary.setOnClickListener(v -> {
                var result = TriggerService.switchRemotePrimary(uid);
                Toast.makeText(this,
                    result.optBoolean("ok", false) ? "已切换到该主控"
                        : result.optString("detail", "切换失败"),
                    Toast.LENGTH_SHORT).show();
                updateStatus();
            });
        }
    }

    /**
     * 总览只给结论与下一步，详细配置进入分组详情。
     */
    private void updateOverview() {
        if (tvOverviewState == null || tvOverviewService == null) {
            return;
        }
        var enabled = TriggerContract.isEnabled(this);
        var remote = TriggerService.remoteStatus();
        var tcp = remote.optBoolean("tcp_connected");
        var ble = TriggerService.isBluetoothRunning();
        var running = enabled && (tcp || ble);
        if (serviceBusy) {
            tvOverviewState.setText("处理中");
            tvOverviewState.setTextColor(getColor(R.color.text_secondary));
        } else if (running) {
            tvOverviewState.setText("运行中");
            tvOverviewState.setTextColor(getColor(R.color.primary));
        } else if (enabled) {
            tvOverviewState.setText("正在启动");
            tvOverviewState.setTextColor(getColor(R.color.warning));
        } else {
            tvOverviewState.setText("已停止");
            tvOverviewState.setTextColor(getColor(R.color.text_secondary));
        }

        var service = new StringBuilder();
        if (enabled) {
            service.append(tcp ? "遥控 TCP 已连接" : "遥控 TCP 等待");
            service.append(" · BLE ")
                .append(TriggerService.isBluetoothAdvertising() ? "广播中" : "已开启");
        }
        tvOverviewService.setText(service.length() == 0 ? "遥控服务未开启" : service);
        tvOverviewDevice.setText(Build.MODEL + " · Android " + Build.VERSION.RELEASE);
        if (tvOverviewRoot != null) {
            tvOverviewRoot.setText(rootChecked
                ? (rootAvailable ? "Root 已授权" : "Root 未授权")
                : "Root 检测中");
            tvOverviewRoot.setTextColor(getColor(!rootChecked ? R.color.text_hint
                : rootAvailable ? R.color.primary : R.color.danger));
        }
        updateServiceButton();
    }

    private void updateServiceButton() {
        if (btnServiceToggle == null) {
            return;
        }
        if (serviceBusy) {
            btnServiceToggle.setText("处理中…");
            return;
        }
        var active = TriggerContract.isEnabled(this);
        btnServiceToggle.setText(active ? "停止服务" : "启动服务");
    }

    private void updateBtStatus() {
        var text = new StringBuilder();
        text.append("服务: ").append(TriggerService.isBluetoothRunning() ? "已启动" : "未启动");
        text.append(" · 广播: ").append(TriggerService.isBluetoothAdvertising() ? "是" : "否");
        text.append(" · 连接: ").append(TriggerService.bluetoothConnectedCount());
        var lastCommand = TriggerService.bluetoothLastCommand();
        if (!lastCommand.isEmpty()) {
            text.append("\n最近指令: ").append(lastCommand);
        }
        var lastResult = TriggerService.bluetoothLastResult();
        if (!lastResult.isEmpty()) {
            text.append("\n最近结果: ").append(lastResult);
        }
        tvBtStatus.setText(text.toString());
    }

    /**
     * 渲染已连接设备列表，支持同时展示多台设备
     */
    private void renderBtDevices() {
        if (llBtDevices == null || tvBtDevicesEmpty == null) {
            return;
        }
        JSONArray array;
        try {
            array = TriggerService.bluetoothDevices();
        } catch (Throwable e) {
            array = new JSONArray();
        }
        var count = array.length();
        tvBtDevicesEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        llBtDevices.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        // 数量未变化时直接复用已有行，避免每 2 秒重建导致闪烁
        if (llBtDevices.getChildCount() != count) {
            llBtDevices.removeAllViews();
            for (var i = 0; i < count; i++) {
                llBtDevices.addView(LayoutInflater.from(this)
                    .inflate(R.layout.item_bt_device, llBtDevices, false));
            }
        }
        for (var i = 0; i < count; i++) {
            var item = array.optJSONObject(i);
            if (item != null) {
                bindBtDevice(llBtDevices.getChildAt(i), item);
            }
        }
    }

    /**
     * 把单台设备详情绑定到列表行
     */
    private void bindBtDevice(View row, JSONObject device) {
        if (row == null) {
            return;
        }
        var address = device.optString("address", "");
        var name = device.optString("name", "");
        var bonded = device.optBoolean("bonded", false);
        var subscribed = device.optBoolean("subscribed", false);
        var mtu = device.optInt("mtu", 23);
        var commands = device.optInt("command_count", 0);
        var connectedSeconds = device.optLong("connected_seconds", 0);
        var lastSeenSeconds = device.optLong("last_seen_seconds", -1);
        var lastCommand = device.optString("last_command", "");

        var tvName = (TextView) row.findViewById(R.id.tv_bt_device_name);
        var tvBond = (TextView) row.findViewById(R.id.tv_bt_device_bond);
        var tvAddress = (TextView) row.findViewById(R.id.tv_bt_device_address);
        var tvMeta = (TextView) row.findViewById(R.id.tv_bt_device_meta);
        var tvState = (TextView) row.findViewById(R.id.tv_bt_device_state);
        var tvLast = (TextView) row.findViewById(R.id.tv_bt_device_last);

        tvName.setText(name.isEmpty() ? address : name);
        tvAddress.setText(address);
        tvBond.setText(bonded
            ? getString(R.string.bt_device_bonded)
            : getString(R.string.bt_device_unbonded));
        tvBond.setBackgroundResource(bonded
            ? R.drawable.bg_pill_primary
            : R.drawable.bg_pill_neutral);
        tvBond.setTextColor(getResources().getColor(
            bonded ? R.color.primary : R.color.text_hint));

        tvMeta.setText(getString(R.string.bt_device_connected_for, duration(connectedSeconds))
            + " · " + getString(R.string.bt_device_mtu, mtu)
            + " · " + getString(subscribed
                ? R.string.bt_device_notify_on
                : R.string.bt_device_notify_off));
        tvState.setText(getString(R.string.bt_device_command_count, commands)
            + (lastSeenSeconds >= 0
                ? " · " + getString(R.string.bt_device_last_seen, duration(lastSeenSeconds))
                : ""));
        tvLast.setText(lastCommand.isEmpty()
            ? getString(R.string.bt_device_no_command)
            : getString(R.string.bt_device_last_command, lastCommand));
    }

    /**
     * 把秒数转成易读的时长
     */
    private static String duration(long seconds) {
        if (seconds < 60) {
            return seconds + " 秒";
        }
        if (seconds < 3600) {
            return (seconds / 60) + " 分 " + (seconds % 60) + " 秒";
        }
        return (seconds / 3600) + " 时 " + ((seconds % 3600) / 60) + " 分";
    }

    private void updateHint() {
        tvHint.setText("本机不再提供 HTTP 8790 接口。\n\n"
            + "遥控链路：设备 → 手机 TCP " + TriggerContract.REMOTE_PORT
            + "（主）+ BLE（兜底）\n"
            + "设备只发按键意图，手机是唯一状态源。\n\n"
            + "设备网页用于配置 WiFi、绑定手机、OTA 与诊断；"
            + "网页上的「测试呼叫」仍可用。\n\n"
            + "注意：手机必须已解锁（或仅滑动锁），微信必须已登录。\n"
            + "SUCCESS 表示本机已触发通话界面，不代表对方已接听。");
    }

    private static String pretty(JSONObject json) {
        try {
            return json.toString(2);
        } catch (Exception e) {
            return json.toString();
        }
    }

    private void showDialog(String title, String message) {
        var view = new TextView(this);
        var padding = (int) (16 * getResources().getDisplayMetrics().density);
        view.setPadding(padding, padding, padding, padding);
        view.setText(message);
        view.setTextSize(11);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        var scroll = new android.widget.ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show();
    }

    // ======================= 版本更新 =======================

    /**
     * 根据缓存和当前任务状态刷新更新卡片
     */
    /**
     * 显示最近一通微信来电，便于确认 Hook 与播报是否生效
     */
    /**
     * 诊断页：把真正影响三态接听/挂断的运行时信息集中到一处，便于远程排查。
     */
    private void renderDiagnostics() {
        if (tvDiag == null || tvDiagSummary == null || btnDiagExpand == null
            || currentPage != SettingsSections.DEVICE) {
            return;
        }
        // su 检测可能等待 10 秒，绝不能放在 UI 线程；这里只读缓存并后台刷新
        RootShell.checkRootAsync(this);
        var battery = KeepAliveHelper.isIgnoringBatteryOptimizations(this);
        batteryWhitelisted = battery;
        try {
            var state = TriggerApi.health(this);
            var voip = state.optJSONObject("voip");
            var root = state.optBoolean("root");
            rootChecked = true;
            rootAvailable = root;
            var wechat = state.optBoolean("wechat_installed");
            var tcp = state.optBoolean("tcp_connected");
            var remote = state.optJSONObject("remote");
            var ble = remote != null && remote.optJSONObject("ble") != null
                && remote.optJSONObject("ble").optBoolean("running");
            var sb = new StringBuilder();
            sb.append("版本      ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
            sb.append("服务      ").append(state.optBoolean("enabled") ? "开" : "关")
                .append("  TCP ").append(tcp ? "已连接" : "等待")
                .append("  BLE ").append(ble ? "运行" : "停止")
                .append("\n");
            sb.append("Root      ").append(root ? "可用" : "不可用")
                .append("  微信 ").append(wechat ? "已安装" : "未安装")
                .append("\n");
            var hookAt = state.optLong("last_hook_report", 0L);
            var hookText = hookAt <= 0 ? "无"
                : new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                    java.util.Locale.getDefault()).format(new java.util.Date(hookAt));
            sb.append("Hook      ").append(hookText).append("\n");
            sb.append("命令      epoch=").append(VoipStore.commandEpoch(this))
                .append(" id=").append(VoipStore.lastCommandId(this)).append("\n");
            if (voip == null) {
                sb.append("通话      无\n");
            } else {
                sb.append("通话      ").append(voip.optString("state", ""))
                    .append("  ").append(voip.optString("name", "未知"))
                    .append("  ").append(voip.optString("type", ""))
                    .append("\n");
                sb.append("call_id   ").append(voip.optString("id", "")).append("\n");
                sb.append("surface   ").append(voip.optString("surface", "")).append("\n");
                sb.append("detail    ").append(voip.optString("detail", "")).append("\n");
            }
            sb.append("链路      TCP ").append(TriggerContract.REMOTE_PORT)
                .append("  BLE 常驻\n");
            sb.append("Token     ").append(mask(TriggerContract.token(this))).append("\n");
            tvDiag.setText(sb.toString());

            var batteryText = battery ? "已加入" : "未加入";
            var summary = new StringBuilder();
            summary.append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE).append("\n");
            summary.append("Root ").append(root ? "已授权" : "未授权")
                .append(" · 电池白名单").append(batteryText).append("\n");
            summary.append("看门狗 ").append(watchdogState).append("\n");
            summary.append("微信 ").append(wechat ? "已安装" : "未安装")
                .append(" · Hook ").append(hookText).append("\n");
            summary.append("服务 ").append(
                state.optBoolean("service_running") ? "运行中" : "已停止")
                .append(" · ").append(tvStatus.getText());
            tvDiagSummary.setText(summary.toString());
        } catch (Throwable e) {
            tvDiagSummary.setText("诊断读取失败：" + e.getMessage());
            tvDiag.setText("诊断读取失败：" + e);
        }
        tvDiag.setVisibility(diagExpanded ? View.VISIBLE : View.GONE);
        btnDiagExpand.setText(diagExpanded ? "原始诊断（收起）" : "原始诊断（展开）");
        btnDiagExpand.setContentDescription(diagExpanded
            ? "收起原始诊断" : "展开原始诊断");
    }

    private static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return "未设置";
        }
        if (value.length() <= 8) {
            return "***";
        }
        return value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }

    private void renderVoipStatus() {
        if (tvVoipStatus == null) {
            return;
        }
        var current = VoipStore.current(this);
        if (current == null) {
            tvVoipStatus.setText("暂无来电记录。收到微信来电后这里会显示联系人、类型与状态。");
            return;
        }
        var name = current.optString("name", "").trim();
        if (name.isEmpty()) {
            name = "未知联系人";
        }
        var video = TriggerContract.CALL_VIDEO.equals(current.optString("type", ""));
        var state = current.optString("state", "");
        String stateText;
        switch (state) {
            case TriggerContract.VS_RINGING:
                stateText = "响铃中";
                break;
            case TriggerContract.VS_ANSWERED:
                stateText = "已接听";
                break;
            case TriggerContract.VS_MISSED:
                stateText = "未接";
                break;
            case TriggerContract.VS_ENDED:
                stateText = "已结束";
                break;
            case TriggerContract.VS_ANSWER_FAILED:
                stateText = "接听失败";
                break;
            default:
                stateText = state;
        }
        var updated = current.optLong("updated_at", 0);
        var time = updated > 0
            ? new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date(updated))
            : "";
        var soundOn = TriggerContract.voipSound(this);
        var speakerOn = TriggerContract.voipSpeaker(this);
        tvVoipStatus.setText(String.format(Locale.ROOT,
            "最近来电：%s（%s）\n状态：%s  %s\n播报：%s  声音总开关：%s\n发起前播报：%s\n接通扬声器：%s",
            name, video ? "视频" : "语音", stateText, time,
            TriggerContract.voipAnnounce(this) ? "已开启" : "已关闭",
            soundOn ? "已开启（最大）" : "已关闭（静音）",
            TriggerContract.outgoingAnnounceBeforeCall(this) ? "已开启（播完再拨）" : "已关闭（直接拨出）",
            soundOn && speakerOn ? "已开启（接通后最大）"
                : !speakerOn ? "已关闭" : "已关闭（声音总开关关闭）"));
    }

    private void renderUpdateState() {
        var current = UpdateManager.currentVersion(this);
        tvUpdateVersion.setText(getString(R.string.update_version_value, current));

        if (UpdateManager.isChecking()) {
            pbUpdate.setVisibility(View.VISIBLE);
            pbUpdate.setIndeterminate(true);
            tvUpdateStatus.setText(R.string.update_checking);
            btnUpdate.setEnabled(false);
            btnUpdate.setText(R.string.update_action_checking);
            return;
        }
        if (UpdateManager.isDownloading()) {
            var percent = UpdateManager.progress();
            pbUpdate.setVisibility(View.VISIBLE);
            pbUpdate.setIndeterminate(percent < 0);
            if (percent >= 0) {
                pbUpdate.setProgress(percent);
            }
            tvUpdateStatus.setText(percent >= 0
                ? getString(R.string.update_status_downloading, percent) : "下载中…");
            btnUpdate.setEnabled(false);
            btnUpdate.setText(R.string.update_action_busy);
            return;
        }

        btnUpdate.setEnabled(true);
        pbUpdate.setVisibility(View.GONE);

        var ready = UpdateManager.downloadedApk(this);
        if (ready != null) {
            tvUpdateStatus.setText(getString(R.string.update_downloaded,
                UpdateManager.formatSize(ready.length())));
            btnUpdate.setText(R.string.update_action_install);
            return;
        }

        var latest = UpdateManager.latest(this);
        if (latest == null) {
            tvUpdateStatus.setText(R.string.update_status_idle);
            btnUpdate.setText(R.string.update_action_check);
            return;
        }
        var compare = UpdateManager.compare(latest.version, current);
        if (compare > 0) {
            tvUpdateStatus.setText(getString(R.string.update_found, latest.version,
                UpdateManager.formatSize(latest.apkSize)));
            btnUpdate.setText(latest.hasApk()
                ? R.string.update_action_download : R.string.update_action_check);
            return;
        }
        if (compare < 0) {
            tvUpdateStatus.setText(getString(R.string.update_ahead, latest.version));
            btnUpdate.setText(R.string.update_action_check);
            return;
        }
        btnUpdate.setText(R.string.update_action_check);
        var checkedAt = UpdateManager.checkedAt(this);
        if (checkedAt > 0) {
            var stamp = new java.text.SimpleDateFormat("MM-dd HH:mm",
                java.util.Locale.ROOT).format(new java.util.Date(checkedAt));
            tvUpdateStatus.setText(getString(R.string.update_latest_at, stamp));
        } else {
            tvUpdateStatus.setText(R.string.update_latest);
        }
    }

    /**
     * 更新按钮：按当前状态决定检查 / 下载 / 安装
     */
    private void onUpdateClicked() {
        if (UpdateManager.isChecking()) {
            toast("正在检查更新，请稍候");
            return;
        }
        if (UpdateManager.isDownloading()) {
            toast("正在下载安装包，请稍候");
            return;
        }
        var ready = UpdateManager.downloadedApk(this);
        if (ready != null) {
            confirmInstall(ready, UpdateManager.latest(this));
            return;
        }
        var latest = UpdateManager.latest(this);
        if (latest != null && UpdateManager.hasNewer(this)) {
            if (latest.hasApk()) {
                confirmDownload(latest);
            } else {
                showUpdateWithoutApk(latest);
            }
            return;
        }
        checkUpdate();
    }

    private void checkUpdate() {
        var started = UpdateManager.check(this, new UpdateManager.CheckCallback() {
            @Override
            public void onSuccess(UpdateInfo latest, boolean hasUpdate) {
                runOnUi(() -> {
                    renderUpdateState();
                    if (!resumed) {
                        toast(hasUpdate ? "发现新版本 v" + latest.version : "已是最新版本");
                        return;
                    }
                    if (hasUpdate) {
                        if (latest.hasApk()) {
                            confirmDownload(latest);
                        } else {
                            showUpdateWithoutApk(latest);
                        }
                    } else {
                        toast("已是最新版本（v"
                            + UpdateManager.currentVersion(TriggerSettingsActivity.this) + "）");
                    }
                });
            }

            @Override
            public void onError(String message) {
                runOnUi(() -> {
                    renderUpdateState();
                    toast(getString(R.string.update_check_failed, message));
                });
            }
        });
        if (!started) {
            toast("正在检查更新，请稍候");
            return;
        }
        renderUpdateState();
    }

    private void confirmDownload(UpdateInfo latest) {
        var notes = latest.notes == null ? "" : latest.notes.trim();
        if (notes.length() > 1200) {
            notes = notes.substring(0, 1200) + "…";
        }
        if (notes.isEmpty()) {
            notes = "该版本没有填写更新说明。";
        }
        var message = notes + "\n\n安装包大小：" + UpdateManager.formatSize(latest.apkSize);
        new AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_dialog_title, latest.version))
            .setMessage(message)
            .setPositiveButton(R.string.update_dialog_download,
                (dialog, which) -> startDownload(latest))
            .setNeutralButton(R.string.update_action_page,
                (dialog, which) -> UpdateManager.openReleasesPage(this))
            .setNegativeButton(R.string.update_dialog_later, null)
            .show();
    }

    private void showUpdateWithoutApk(UpdateInfo latest) {
        new AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_dialog_title, latest.version))
            .setMessage("该版本没有上传 APK 附件，请到发布页手动下载。")
            .setPositiveButton(R.string.update_action_page,
                (dialog, which) -> UpdateManager.openReleasesPage(this))
            .setNegativeButton(R.string.update_dialog_later, null)
            .show();
    }

    private void startDownload(UpdateInfo latest) {
        var started = UpdateManager.download(this, latest, new UpdateManager.DownloadCallback() {
            @Override
            public void onProgress(int percent, long downloaded, long total) {
                runOnUi(() -> {
                    pbUpdate.setVisibility(View.VISIBLE);
                    pbUpdate.setIndeterminate(percent < 0);
                    if (percent >= 0) {
                        pbUpdate.setProgress(percent);
                    }
                    tvUpdateStatus.setText(percent >= 0
                        ? getString(R.string.update_downloading, percent,
                            UpdateManager.formatSize(downloaded),
                            UpdateManager.formatSize(total))
                        : getString(R.string.update_downloading_unknown,
                            UpdateManager.formatSize(downloaded)));
                    btnUpdate.setEnabled(false);
                    btnUpdate.setText(R.string.update_action_busy);
                });
            }

            @Override
            public void onSuccess(File apk) {
                runOnUi(() -> {
                    if (!resumed) {
                        renderUpdateState();
                        toast("新版安装包已下载完成");
                        return;
                    }
                    confirmInstall(apk, latest);
                    renderUpdateState();
                });
            }

            @Override
            public void onError(String message) {
                runOnUi(() -> {
                    renderUpdateState();
                    toast(getString(R.string.update_download_failed, message));
                });
            }
        });
        if (!started) {
            toast("正在下载安装包，请稍候");
            return;
        }
        renderUpdateState();
    }

    private void confirmInstall(File apk, UpdateInfo latest) {
        var version = latest == null ? "" : latest.version;
        var message = getString(R.string.update_install_message);
        var apkVersion = UpdateManager.apkVersion(this, apk);
        if (!apkVersion.isEmpty() && UpdateManager.compare(apkVersion,
            UpdateManager.currentVersion(this)) == 0) {
            // 发布包可能忘记改版本号，提前说明，避免装完发现没有任何变化
            message += "\n\n注意：该安装包内部版本是 " + apkVersion
                + "，与当前版本相同，安装后不会升级。通常是发布时没有更新版本号，"
                + "可以等作者重新发布新版本。";
        }
        new AlertDialog.Builder(this)
            .setTitle(version.isEmpty() ? getString(R.string.update_action_install)
                : getString(R.string.update_install_title, version))
            .setMessage(message)
            .setPositiveButton(R.string.update_install_confirm, (dialog, which) -> {
                if (!UpdateManager.install(this, apk)) {
                    renderUpdateState();
                }
            })
            .setNegativeButton(R.string.update_install_cancel, null)
            .show();
    }

    /**
     * 后台回调切回主线程，页面已销毁时直接丢弃
     */
    private void runOnUi(Runnable action) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            action.run();
        });
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
