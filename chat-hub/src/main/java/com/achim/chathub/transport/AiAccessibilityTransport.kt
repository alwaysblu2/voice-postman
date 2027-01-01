package com.achim.chathub.transport

import android.content.Context
import android.content.pm.PackageManager
import com.achim.chathub.accessibility.ChatDeliveryService
import com.achim.chathub.delivery.DeliveryBus
import java.util.UUID

/**
 * 담당 AI 앱으로의 실제 전달 전송.
 *
 * 에이전트에 연결된 앱 패키지([packageFor])가 없거나 설치돼 있지 않거나 접근성
 * 서비스가 꺼져 있으면 실패 결과를 보고 목록에 남기고 false를 돌려준다.
 * 전달 가능하면 [DeliveryBus]에 넣고 true를 돌려준다(실제 입력·전송은
 * 접근성 서비스가 비동기로 수행하고 결과를 results로 보낸다).
 */
class AiAccessibilityTransport(
    context: Context,
    private val packageFor: (String) -> String?
) : TransportInterface {

    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager

    override val isConnected: Boolean
        get() = true

    override suspend fun connect(): Boolean = true

    override suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean {
        val packageName = packageFor(receiverId)?.trim().orEmpty()
        if (packageName.isEmpty()) {
            emitFailure(receiverId, "", "앱이 연결되지 않았습니다. AI 관리에서 앱을 연결하세요.")
            return false
        }
        if (!isLaunchable(packageName)) {
            emitFailure(receiverId, packageName, "연결된 앱이 설치되어 있지 않습니다: $packageName")
            return false
        }
        if (!DeliveryBus.isServiceEnabled(appContext, ChatDeliveryService::class.java)) {
            emitFailure(receiverId, packageName, "접근성 서비스가 꺼져 있습니다")
            return false
        }
        val request = DeliveryBus.Request(
            id = UUID.randomUUID().toString(),
            taskId = taskId,
            receiverId = receiverId,
            packageName = packageName,
            text = payload
        )
        if (!DeliveryBus.tryEnqueue(request)) {
            emitFailure(receiverId, packageName, "전달 대기열이 가득 찼습니다")
            return false
        }
        return true
    }

    private fun isLaunchable(packageName: String): Boolean =
        try {
            packageManager.getLaunchIntentForPackage(packageName) != null
        } catch (_: Exception) {
            false
        }

    private fun emitFailure(receiverId: String, packageName: String, message: String) {
        DeliveryBus.emitResult(
            DeliveryBus.Result(
                id = UUID.randomUUID().toString(),
                receiverId = receiverId,
                packageName = packageName,
                success = false,
                message = message
            )
        )
    }

    override suspend fun disconnect() = Unit
}
