package com.achim.chathub.delivery

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/** 접근성 서비스를 거쳐 AI 앱 입력창에 넣고 전송까지 하는 전달 요청/결과. */
object DeliveryBus {

    data class Request(
        val id: String = UUID.randomUUID().toString(),
        val taskId: String,
        val receiverId: String,
        val packageName: String,
        val text: String
    )

    data class Result(
        val id: String,
        val receiverId: String,
        val packageName: String,
        val success: Boolean,
        val message: String
    )

    private val channel = Channel<Request>(Channel.BUFFERED)
    private val _results = MutableSharedFlow<Result>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val results: SharedFlow<Result> = _results.asSharedFlow()

    /** 접근성 서비스가 순서대로 소비하는 요청 채널. */
    fun requests(): ReceiveChannel<Request> = channel

    fun tryEnqueue(request: Request): Boolean = channel.trySend(request).isSuccess

    fun emitResult(result: Result) {
        _results.tryEmit(result)
    }

    /** 우리 앱의 접근성 서비스가 시스템 설정에서 켜져 있는지 확인한다. */
    fun isServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
        val appContext = context.applicationContext
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val am = appContext.getSystemService(Context.ACCESSIBILITY_SERVICE)
                    as? android.view.accessibility.AccessibilityManager ?: return false
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    .any { info ->
                        val si = info.resolveInfo?.serviceInfo ?: return@any false
                        si.packageName == appContext.packageName && si.name == serviceClass.name
                    }
            } else {
                val setting = Settings.Secure.getString(
                    appContext.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val component = ComponentName(appContext, serviceClass)
                setting.split(':').any {
                    it.equals(component.flattenToString(), ignoreCase = true) ||
                        it.equals(component.flattenToShortString(), ignoreCase = true)
                }
            }
        } catch (_: Exception) {
            false
        }
    }
}
