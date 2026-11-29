package com.example.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Process
import com.example.contracts.DeviceHardwareProbe
import com.example.domain.DeviceHardwareInfo

class AndroidDeviceHardwareProbe(
    private val context: Context
) : DeviceHardwareProbe {

    override fun getProcessPssMb(): Float {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pid = Process.myPid()
        val memInfos = am?.getProcessMemoryInfo(intArrayOf(pid))
        val pssKb = memInfos?.firstOrNull()?.totalPss ?: (Debug.getNativeHeapAllocatedSize() / 1024L).toInt()
        return pssKb / 1024f
    }

    override fun getDeviceHardwareInfo(): DeviceHardwareInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availableRamMb = memInfo.availMem / (1024L * 1024L)
        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val is64Bit = supportedAbis.any { it.contains("64") }
        return DeviceHardwareInfo(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            primaryAbi = supportedAbis.firstOrNull() ?: "unknown",
            supportedAbis = supportedAbis,
            is64BitSupported = is64Bit,
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            androidVersion = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT
        )
    }
}
