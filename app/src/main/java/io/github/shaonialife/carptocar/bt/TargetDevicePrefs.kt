package io.github.shaonialife.carptocar.bt

import android.content.Context

/**
 * 连接前必须选定目标车机。未选择时禁止主动拨号和接受回连。
 *
 * 存地址 + 名称快照：地址是判定依据（大小写不敏感比对），名称用于 UI 与 CarLife 握手
 * （设备可能改名，展示以快照为准，不用时重新选择即可）。
 */
object TargetDevicePrefs {
    private const val PREFS = "target_device"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"

    data class Target(
        val address: String,
        val name: String,
    )

    /** null = 尚未选择车机。 */
    fun get(context: Context): Target? {
        // 一次读取同一份快照，避免换车时混用两台车的地址与名称。
        val values = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        val address = (values[KEY_ADDRESS] as? String)?.takeIf { it.isNotBlank() } ?: return null
        return Target(address = address, name = values[KEY_NAME] as? String ?: address)
    }

    fun set(
        context: Context,
        target: Target,
    ) {
        BtOutbound.invalidatePendingOperations()
        CarApproachPrefs.clearAclObservation()
        CarApproachPrefs.markTriggered(context, 0L)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_ADDRESS, target.address)
            .putString(KEY_NAME, target.name)
            .apply()
    }

    fun matches(
        target: Target,
        address: String?,
    ): Boolean = BtDialPolicy.matchesTarget(target.address, address)
}
