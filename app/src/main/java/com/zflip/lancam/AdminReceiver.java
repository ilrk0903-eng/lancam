package com.zflip.lancam;

import android.app.admin.DeviceAdminReceiver;

/**
 * 设备管理器接收器：用于网页端远程锁定手机屏幕（DevicePolicyManager.lockNow）。
 * 需用户在手机端「设置 → 设备管理器」里激活一次本应用。
 */
public class AdminReceiver extends DeviceAdminReceiver {
}
