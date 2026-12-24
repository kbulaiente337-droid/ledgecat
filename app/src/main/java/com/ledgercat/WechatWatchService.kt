// 路径: app/src/main/java/com/ledgercat/WechatWatchService.kt
package com.ledgercat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode

/** 用系统无障碍服务读取微信聊天窗口里的转账/红包卡片，拿到金额后立刻记账。 */
class WechatWatchService : AccessibilityService() {

    private var lastCheckAt = 0L
    private var lastSig = ""
    private var lastSigAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.packageNames = arrayOf("com.tencent.mm")
        info.notificationTimeout = 200L
        info.flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
        Ledger.init(applicationContext)
    }

    override fun onInterrupt() {
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() != "com.tencent.mm") return
        val now = System.currentTimeMillis()
        if (now - lastCheckAt < 800L) return
        lastCheckAt = now
        val root = rootInActiveWindow ?: event.source ?: return
        val texts = ArrayList<String>()
        collect(root, texts, 0)
        if (texts.isEmpty()) return
        handle(texts, now)
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 25 || out.size > 300) return
        val t = node.text?.toString() ?: node.contentDescription?.toString()
        if (!t.isNullOrBlank()) out.add(t.trim())
        var i = 0
        while (i < node.childCount) {
            collect(node.getChild(i), out, depth + 1)
            i++
        }
    }

    private fun handle(texts: List<String>, now: Long) {
        val all = texts.joinToString(" | ")
        if (!all.contains("转账") && !all.contains("红包")) return

        val money = Regex("¥\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)").find(all) ?: return
        val value = money.groupValues[1].replace(",", "").toBigDecimalOrNull() ?: return
        if (value.signum() <= 0) return
        val cents = value.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
        if (cents < 1L) return

        val isOut = OUT_HINTS.any { all.contains(it) }
        val isIn = IN_HINTS.any { all.contains(it) }
        if (!isOut && !isIn) return
        val direction = if (isOut) Direction.EXPENSE else Direction.INCOME
        val category = if (all.contains("红包")) "红包" else "转账"

        val sig = cents.toString() + "|" + direction + "|" + category
        if (sig == lastSig && now - lastSigAt < 600000L) return
        lastSig = sig
        lastSigAt = now

        val parsed = ParsedTx(
            amountCents = cents,
            direction = direction,
            channel = Channel.WECHAT,
            category = category,
            merchant = null,
            accountTail = null,
            occurredAt = now,
            source = TxSource.NOTIFICATION,
            rawText = "读屏: " + all.take(180),
            dedupeKey = "WXACC|" + direction + "|" + category + "|" + cents + "|" + (now / 60000L)
        )

        Ledger.scope.launch {
            runCatching {
                Ledger.init(applicationContext)
                val rows = Ledger.repo.transactions.first()
                val pending = rows.firstOrNull {
                    it.amountCents == 0L && it.category == category &&
                        kotlin.math.abs(now - it.occurredAt) < 1800000L
                }
                if (pending != null) {
                    Ledger.repo.fillAmount(pending.id, cents)
                } else {
                    Ledger.repo.save(parsed)
                }
            }
        }
    }

    companion object {
        private val OUT_HINTS = listOf(
            "转账给", "已转账给", "你已发出", "发出红包", "你的红包", "领取了你的",
            "已支付", "成功付款", "已被接收"
        )
        private val IN_HINTS = listOf(
            "请收款", "待收款", "待确认收款", "已收款", "已存入零钱", "已到账",
            "收到", "已领取", "领取了红包", "待领取", "已收下"
        )
    }
}
