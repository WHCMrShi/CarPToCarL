package io.github.shaonialife.carptocar.iap2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.AccessNetworkConstants
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.io.ByteArrayOutputStream

/** iAP2 §95.7.4–5. Each empty parameter in 0x4157 requests the same parameter in 0x4158. */
internal data class CommunicationsUpdate(
    val cellular: Boolean? = null,
    val voiceCapable: Boolean? = null,
    val airplaneMode: Boolean? = null,
    val signalBars: Int? = null,
    val registration: Registration = Registration.UNKNOWN,
    val operator: String? = null,
    val simAbsent: Boolean = false,
    val microphoneMuted: Boolean? = null,
    val inCall: Boolean? = null,
) {
    enum class Registration(val wire: Int) {
        UNKNOWN(0), NOT_REGISTERED(1), SEARCHING(2), HOME(4), ROAMING(5), EMERGENCY_ONLY(6);

        companion object {
            fun from(state: Int?, roaming: Boolean, searching: Boolean, emergencyOnly: Boolean): Registration = when (state) {
                ServiceState.STATE_IN_SERVICE -> if (roaming) ROAMING else HOME
                ServiceState.STATE_EMERGENCY_ONLY -> EMERGENCY_ONLY
                ServiceState.STATE_OUT_OF_SERVICE -> when {
                    emergencyOnly -> EMERGENCY_ONLY
                    searching -> SEARCHING
                    else -> NOT_REGISTERED
                }
                ServiceState.STATE_POWER_OFF -> NOT_REGISTERED
                else -> UNKNOWN
            }
        }
    }

    fun encode(requested: Set<Int>): ByteArray {
        val body = ByteArrayOutputStream()
        fun number(id: Int, value: Int?) {
            if (id in requested && value != null) body.write(Iap2Csm.u8(id, value))
        }
        fun flag(id: Int, value: Boolean?) = number(id, value?.let { if (it) 1 else 0 })

        if (cellular == true) {
            number(SIGNAL, if (airplaneMode == true) 0 else signalBars)
            number(REGISTRATION, registration.wire)
        }
        flag(AIRPLANE, airplaneMode)
        if (cellular == true && CARRIER in requested) {
            val name = when {
                simAbsent -> "无SIM卡"
                registration == Registration.SEARCHING -> "正在搜索…"
                registration == Registration.NOT_REGISTERED -> "无服务"
                else -> operator
            }
            if (!name.isNullOrBlank() && '\u0000' !in name) body.write(Iap2Csm.string(CARRIER, name))
        }
        flag(5, cellular)
        flag(TELEPHONY, voiceCapable)
        flag(7, false) // FaceTime Audio
        flag(8, false) // FaceTime Video
        flag(MUTE, microphoneMuted)
        if (inCall == false) number(CALL_COUNT, 0) // Telecom exposes presence, not the number of active calls.
        // No public voicemail count for this app. The bridge implements none of the six iAP2 call controls.
        for (id in 12..17) flag(id, false)
        return body.toByteArray()
    }

    companion object {
        private const val SIGNAL = 0
        private const val REGISTRATION = 1
        private const val AIRPLANE = 2
        private const val CARRIER = 4
        private const val TELEPHONY = 6
        private const val MUTE = 9
        private const val CALL_COUNT = 10

        fun reply(context: Context?, request: ByteArray): ByteArray {
            val fields = Iap2Csm.parseParams(request).filter { it.value.isEmpty() }.map { it.id }.toSet()
            val status = if (context == null || fields.isEmpty()) CommunicationsUpdate() else read(context, fields)
            return status.encode(fields)
        }

        private fun read(context: Context, fields: Set<Int>): CommunicationsUpdate {
            val cellular = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
            val phones = context.getSystemService(TelephonyManager::class.java)
            val needsNetwork = SIGNAL in fields || REGISTRATION in fields || CARRIER in fields
            // Use one system-selected line even when a dual-SIM phone has no fixed outgoing voice SIM.
            val selected = if (cellular && needsNetwork) {
                val id = SubscriptionManager.getDefaultSubscriptionId()
                if (SubscriptionManager.isUsableSubscriptionId(id)) phones?.createForSubscriptionId(id) else null
            } else null
            val canReadPhone = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
            val service = if (canReadPhone && selected != null && (REGISTRATION in fields || CARRIER in fields)) {
                readIfAvailable {
                    if (Build.VERSION.SDK_INT >= 33) selected.getServiceState(TelephonyManager.INCLUDE_LOCATION_DATA_NONE)
                    else selected.serviceState
                }
            } else null
            // Android may expose emergency-only WWAN service alongside an out-of-service voice state.
            val emergencyOnly = service?.state == ServiceState.STATE_OUT_OF_SERVICE && service.networkRegistrationInfoList.any {
                it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN &&
                    it.availableServices.singleOrNull() == NetworkRegistrationInfo.SERVICE_TYPE_EMERGENCY
            }
            val airplane = if (AIRPLANE in fields || SIGNAL in fields) {
                when (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, -1)) {
                    0 -> false
                    1 -> true
                    else -> null
                }
            } else null

            val simState = if (cellular && CARRIER in fields) readIfAvailable { (selected ?: phones)?.simState } else null
            val operator = if (CARRIER in fields) {
                readIfAvailable { selected?.networkOperatorName }?.takeIf(String::isNotBlank)
                    ?: service?.operatorAlphaLong?.takeIf(String::isNotBlank) ?: service?.operatorAlphaShort
            } else null
            return CommunicationsUpdate(
                cellular = cellular,
                voiceCapable = if (TELEPHONY in fields) phones?.isVoiceCapable else null,
                airplaneMode = airplane,
                signalBars = if (SIGNAL in fields && airplane != true) readIfAvailable { selected?.signalStrength?.level } else null,
                registration = Registration.from(service?.state, service?.roaming == true, service?.isSearching == true, emergencyOnly),
                operator = operator,
                simAbsent = simState == TelephonyManager.SIM_STATE_ABSENT,
                microphoneMuted = if (MUTE in fields) context.getSystemService(AudioManager::class.java)?.isMicrophoneMute else null,
                inCall = if (CALL_COUNT in fields && canReadPhone) {
                    readIfAvailable { context.getSystemService(TelecomManager::class.java)?.isInCall }
                } else null,
            )
        }

        // A missing radio feature or a denied/revoked permission affects only its own reading.
        private inline fun <T> readIfAvailable(read: () -> T): T? = try {
            read()
        } catch (_: SecurityException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }
}
