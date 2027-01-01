package com.achim.chathub.core

import com.achim.chathub.data.model.Message
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/**
 * 중복 메시지 판정 계약.
 *
 * 중복 판정 키:
 *   dedupKey = SHA-256(taskId + senderId + receiverId + normalizedContent)
 *
 * 재시도 식별자인 attemptId는 키 재료에 넣지 않는다.
 * 같은 작업의 같은 내용은 재시도해도 중복이며, 명시적인 재전송 정책에서만
 * [release] 후 다시 등록한다.
 */
interface DedupManager {
    /**
     * 중복 판정 키를 만든다.
     *
     * 재료: taskId, senderId, receiverId, 정규화된 content.
     * attemptId는 키에 넣지 않는다(재시도로 중복 전송을 우회하지 못하게 하기 위함).
     */
    fun createKey(message: Message): String {
        val material = buildString {
            append(message.taskId.orEmpty())
            append(ContentHash.FIELD_SEPARATOR)
            append(message.senderId.trim())
            append(ContentHash.FIELD_SEPARATOR)
            append(message.receiverId.orEmpty().trim())
            append(ContentHash.FIELD_SEPARATOR)
            append(ContentHash.normalize(message.content))
        }
        return ContentHash.sha256Hex(material)
    }

    suspend fun isDuplicate(key: String): Boolean

    suspend fun register(key: String)

    /**
     * 확인과 등록을 한 번에 원자적으로 처리한다.
     * 새로 등록되면 true, 이미 있으면 false.
     */
    suspend fun checkAndRegister(key: String): Boolean

    /** 전송 실패 등으로 등록을 되돌려야 할 때만 사용한다. */
    suspend fun release(key: String)
}

/**
 * 메모리 내 구현. Mutex로 check-and-register를 원자적으로 보장한다.
 *
 * 프로덕션에서는 Room의 중복 키 테이블 + UNIQUE 인덱스(INSERT OR IGNORE 결과로 판정)로
 * 교체하면 같은 인터페이스([DedupManager])를 그대로 유지할 수 있다.
 * 전역 순서 보장을 위해 [maxEntries]를 넘으면 가장 오래된 키부터 제거한다.
 */
class InMemoryDedupManager(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) : DedupManager {
    private val mutex = Mutex()
    private val keys = LinkedHashSet<String>()

    override suspend fun isDuplicate(key: String): Boolean = mutex.withLock { keys.contains(key) }

    override suspend fun register(key: String) {
        mutex.withLock { rememberLocked(key) }
    }

    override suspend fun checkAndRegister(key: String): Boolean = mutex.withLock {
        if (keys.contains(key)) {
            false
        } else {
            rememberLocked(key)
            true
        }
    }

    override suspend fun release(key: String) {
        mutex.withLock { keys.remove(key) }
    }

    private fun rememberLocked(key: String) {
        if (keys.size >= maxEntries && keys.isNotEmpty()) {
            val oldest = keys.iterator()
            oldest.next()
            oldest.remove()
        }
        keys.add(key)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 10_000
    }
}

/**
 * 중복 차단을 하지 않는 구현. 같은 글 재전송을 허용할 때 쓴다.
 * (키를 기억하지 않으므로 checkAndRegister는 항상 true를 돌려준다.)
 */
class AllowAllDedupManager : DedupManager {
    override suspend fun isDuplicate(key: String): Boolean = false

    override suspend fun register(key: String) = Unit

    override suspend fun checkAndRegister(key: String): Boolean = true

    override suspend fun release(key: String) = Unit
}

/** 본문 정규화와 SHA-256 해시 도우미. */
object ContentHash {
    /** 필드 구분자(U+001F). 본문에 나타날 수 없는 제어 문자를 사용한다. */
    const val FIELD_SEPARATOR: Char = '\u001F'

    private val WHITESPACE = Regex("\\s+")

    /** 앞뒤 공백 제거, 연속 공백/줄바꿈을 한 칸으로 축약. */
    fun normalize(content: String): String = content.trim().replace(WHITESPACE, " ")

    fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString(separator = "") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    /** 메시지 본문의 정규화 해시. LoopGuard의 반복 해시 검사에 쓴다. */
    fun contentHashOf(content: String): String = sha256Hex(normalize(content))
}
