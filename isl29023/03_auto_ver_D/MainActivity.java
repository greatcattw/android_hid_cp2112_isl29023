package com.example.isl29023d;

//package com.example.cp2112_eeprom_04;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.HashMap;

public class MainActivity extends AppCompatActivity {

    private static final int CP2112_VENDOR_ID = 0x10C4;
    private static final int CP2112_PRODUCT_ID = 0xEA90;

    /*
     * ISL29023 目前設定:
     * Range = 4000 lux
     * ADC resolution = 16-bit
     *
     * Lux = Raw * 4000 / 65536
     */
    private static final double ISL29023_LUX_RANGE = 4000.0;
    private static final double ISL29023_ADC_COUNTS = 65536.0;

    /*
     * 自動讀取間隔:
     * 模式 B：讀完後等待 500ms 再讀下一次
     */
    private static final long AUTO_READ_DELAY_MS = 500;

    private UsbManager usbManager;

    private TextView tvValue;

    private UsbDevice cp2112UsbDevice;
    private Cp2112Device cp2112Device;
    private ISL29023 isl29023;

    private boolean isInitialized = false;

    /*
     * 自動讀取控制
     *
     * volatile:
     * 因為 isAutoReading 會被 UI thread 和背景 thread 同時讀寫。
     */
    private volatile boolean isAutoReading = false;

    /*
     * 避免同一時間啟動兩個 readRawWord()
     */
    private volatile boolean isReadInProgress = false;

    /*
     * 用 Main Handler 做排程。
     * 但實際 USB I/O 會在 new Thread 裡執行，不會卡 UI thread。
     */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Runnable autoReadRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAutoReading) {
                return;
            }

            if (!checkInitialized()) {
                stopAutoRead();
                return;
            }

            /*
             * 若前一次讀取還沒結束，不再開新的讀取。
             * 這是保護 CP2112，避免 USB I/O 重疊。
             */
            if (isReadInProgress) {
                mainHandler.postDelayed(this, AUTO_READ_DELAY_MS);
                return;
            }

            isReadInProgress = true;

            new Thread(() -> {
                try {
                    Integer rawValue = isl29023.readRawWord();

                    if (!isAutoReading) {
                        return;
                    }

                    if (rawValue == null) {
                        showValue("讀取失敗或逾時\n自動讀取仍繼續...");
                    } else {
                        double lux = convertRawToLux(rawValue);

                        showValue(String.format(
                                "Lux: %.2f lx\n0x%04X",
                                lux,
                                rawValue
                        ));
                    }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();

                    if (isAutoReading) {
                        showValue("讀取被中斷: " + e.getMessage());
                    }

                } catch (Exception e) {
                    if (isAutoReading) {
                        showValue("讀取異常: " + e.getMessage());
                    }

                    e.printStackTrace();

                } finally {
                    isReadInProgress = false;

                    /*
                     * 模式 B：
                     * 讀完後等待 500ms 再讀下一次。
                     */
                    if (isAutoReading) {
                        mainHandler.postDelayed(autoReadRunnable, AUTO_READ_DELAY_MS);
                    }
                }
            }).start();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        tvValue = findViewById(R.id.tvValue);

        showValue("請按 Init 初始化 CP2112");
    }

    // ============================================================
    // Init Button onClick
    // XML:
    // android:onClick="btn_init"
    // ============================================================

    public void btn_init(View v) {
        /*
         * Init 前先停止自動讀取。
         * 避免正在讀 CP2112 時，又重新 close/open USB。
         */
        stopAutoRead();

        showValue("初始化中...");

        new Thread(() -> {
            closeCurrentDevice();

            cp2112UsbDevice = findCp2112Device();

            if (cp2112UsbDevice == null) {
                showValue("錯誤: 未找到 CP2112 裝置");
                return;
            }

            log(String.format(
                    "找到 CP2112: VID=0x%04X, PID=0x%04X",
                    cp2112UsbDevice.getVendorId(),
                    cp2112UsbDevice.getProductId()
            ));

            if (!usbManager.hasPermission(cp2112UsbDevice)) {
                requestUsbPermission(cp2112UsbDevice);
                showValue("請允許 USB 權限後，再按一次 Init");
                return;
            }

            cp2112Device = new Cp2112Device(
                    usbManager,
                    cp2112UsbDevice,
                    this::log
            );

            boolean openOk = cp2112Device.open();

            if (!openOk) {
                isInitialized = false;
                showValue("錯誤: CP2112 初始化失敗");
                closeCurrentDevice();
                return;
            }

            isl29023 = new ISL29023(
                    cp2112Device,
                    this::log
            );

            /*
             * CP2112 初始化成功後，設定 ISL29023。
             *
             * 目前你的原始程式順序是:
             * 1. Register 0x00 = 0xA0
             * 2. Register 0x01 = 0x01
             *
             * 我這裡先維持你附件中的順序，不額外改動。
             */
            boolean rangeOk;
            boolean sensorInitOk;

            try {
                /*
                 * 設定 ISL29023 連續轉換亮度模式。
                 *
                 * Register 0x00 = 0xA0
                 */
                sensorInitOk = isl29023.initContinuousAlsMode();

                Thread.sleep(10);

                /*
                 * 設定 ISL29023 最大亮度範圍為 4000 lux。
                 *
                 * Register 0x01 = 0x01
                 */
                rangeOk = isl29023.setRange4000Lux();

                if (!rangeOk) {
                    showValue("錯誤: ISL29023 設定 4000 lux 範圍失敗");
                    closeCurrentDevice();
                    return;
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                showValue("ISL29023 初始化被中斷");
                closeCurrentDevice();
                return;

            } catch (Exception e) {
                showValue("ISL29023 初始化異常: " + e.getMessage());
                closeCurrentDevice();
                return;
            }

            if (!sensorInitOk) {
                showValue("錯誤: ISL29023 初始化失敗");
                closeCurrentDevice();
                return;
            }

            isInitialized = true;

            showValue("CP2112 / ISL29023 初始化完成\nRange: 4000 lux");
        }).start();
    }

    // ============================================================
    // Read Button onClick
    // XML:
    // android:onClick="btn_read"
    // ============================================================

    public void btn_read(View v) {
        /*
         * 選項 B：
         * Read 是重新開始。
         *
         * 所以每次按 Read，先停掉舊 loop，再啟動新的 loop。
         */
        stopAutoRead();

        if (!checkInitialized()) {
            return;
        }

        startAutoRead();
    }

    // ============================================================
    // 啟動自動讀取
    // ============================================================

    private void startAutoRead() {
        if (!checkInitialized()) {
            return;
        }

        isAutoReading = true;
        isReadInProgress = false;

        showValue("連續讀取中...\n每次讀完後等待 500ms");

        /*
         * 立即讀第一次，不先等 500ms。
         */
        mainHandler.post(autoReadRunnable);
    }

    // ============================================================
    // 停止自動讀取
    // ============================================================

    private void stopAutoRead() {
        isAutoReading = false;

        /*
         * 移除尚未執行的下一次排程。
         *
         * 如果目前剛好有背景讀取 thread 正在執行，
         * 它會在讀完後看到 isAutoReading=false，
         * 因此不會再排下一次。
         */
        mainHandler.removeCallbacks(autoReadRunnable);
    }

    // ============================================================
    // Raw 轉 Lux
    // ============================================================

    private double convertRawToLux(int rawValue) {
        return rawValue * ISL29023_LUX_RANGE / ISL29023_ADC_COUNTS;
    }

    // ============================================================
    // 尋找 CP2112 USB Device
    // ============================================================

    private UsbDevice findCp2112Device() {
        HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();

        for (UsbDevice device : deviceList.values()) {
            if (device.getVendorId() == CP2112_VENDOR_ID &&
                    device.getProductId() == CP2112_PRODUCT_ID) {
                return device;
            }
        }

        return null;
    }

    // ============================================================
    // 要求 USB 權限
    // ============================================================

    private void requestUsbPermission(UsbDevice device) {
        PendingIntent permissionIntent = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE
        );

        usbManager.requestPermission(device, permissionIntent);
    }

    // ============================================================
    // 檢查是否已初始化
    // ============================================================

    private boolean checkInitialized() {
        if (!isInitialized || cp2112Device == null || isl29023 == null) {
            showValue("錯誤: 尚未初始化，請先按 Init");
            return false;
        }

        if (!cp2112Device.isOpened()) {
            showValue("錯誤: CP2112 尚未開啟，請重新按 Init");
            isInitialized = false;
            return false;
        }

        return true;
    }

    // ============================================================
    // 關閉目前 CP2112
    // ============================================================

    private void closeCurrentDevice() {
        /*
         * 關閉 USB 前先停止自動讀取。
         */
        stopAutoRead();

        try {
            if (cp2112Device != null) {
                cp2112Device.close();
            }
        } catch (Exception e) {
            log("關閉 CP2112 發生異常: " + e.getMessage());
        }

        cp2112Device = null;
        isl29023 = null;
        cp2112UsbDevice = null;
        isInitialized = false;
    }

    // ============================================================
    // Activity 進入背景
    //
    // 按 Home、切換 App、畫面被其他 Activity 蓋住時，
    // 通常會進入 onPause()。
    //
    // 需求:
    // 手機按下 Home 鍵，就停止更新。
    // 使用者回到程式，不自動恢復，要再按 Read。
    // ============================================================

    @Override
    protected void onPause() {
        stopAutoRead();
        super.onPause();
    }

    // ============================================================
    // Activity 結束時釋放 USB
    // ============================================================

    @Override
    protected void onDestroy() {
        stopAutoRead();
        closeCurrentDevice();
        super.onDestroy();
    }

    // ============================================================
    // UI 顯示
    // ============================================================

    private void showValue(String message) {
        runOnUiThread(() -> tvValue.setText(message));
    }

    // ============================================================
    // Log
    // ============================================================

    private void log(String message) {
        android.util.Log.d("CP2112_ISL29023", message);
    }
}
