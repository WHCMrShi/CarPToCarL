package io.github.shaonialife.carptocar.iap2

import android.content.Context
import android.telecom.TelecomManager
import io.github.shaonialife.carptocar.media.Q4CallNotifications

internal class AndroidPhoneSource(
    private val context: Context,
    private val log: (String) -> Unit,
) : Q4PhoneSource {
    override fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable {
        val main = context.mainExecutor
        var monitor: Q4CellularMonitor? = null
        var notifications: AutoCloseable? = null
        main.execute {
            var snapshot = Q4PhoneSnapshot()
            val calls = if (includeCalls) {
                val telecom = context.getSystemService(TelecomManager::class.java)
                Q4LiveCalls(setOfNotNull(telecom?.defaultDialerPackage, telecom?.systemDialerPackage))
            } else null
            fun changed(next: List<Q4CallUpdate>) {
                if (next != snapshot.calls) {
                    snapshot = snapshot.copy(calls = next)
                    publish(snapshot)
                }
            }
            val cellular = Q4CellularMonitor(
                context, log,
                onUpdate = {
                    snapshot = snapshot.copy(cellular = it)
                    publish(snapshot)
                },
                onCallState = { if (calls != null) changed(calls.phoneState(it)) },
            )
            if (!cellular.start()) return@execute
            monitor = cellular
            if (calls != null) {
                notifications = Q4CallNotifications.subscribe { changed(calls.notifications(it)) }
            }
        }
        return AutoCloseable {
            main.execute {
                notifications?.close()
                monitor?.stop()
            }
        }
    }
}
