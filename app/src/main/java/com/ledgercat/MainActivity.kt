// 路径: app/src/main/java/com/ledgercat/MainActivity.kt
// 单文件版：解析引擎 + 数据库 + 采集服务 + 界面，全在这一个文件里。
package com.ledgercat

import android.Manifest
import android.app.Application
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
// ========== 一、数据模型 ==========

enum class Direction { EXPENSE, INCOME }

enum class Channel(val label: String) {
    WECHAT("微信"), ALIPAY("支付宝"), BANK("银行卡"), CASH("现金"), OTHER("其他")
}

enum class TxSource(val label: String) {
    NOTIFICATION("通知"), SMS("短信"), MANUAL("手动")
}

data class ParsedTx(
    val amountCents: Long,
    val direction: Direction,
    val channel: Channel,
    val category: String,
    val merchant: String?,
    val accountTail: String?,
    val occurredAt: Long,
    val source: TxSource,
    val rawText: String,
    val dedupeKey: String
)

// ========== 二、解析引擎 ==========

object PayParser {

    private val NOISE = Regex(
        "验证码|校验码|动态码|动态密码|交易失败|支付失败|扣款失败|付款失败|余额不足|密码错误|" +
            "领券|抽奖|待领取|已过期|限时|折扣券|满减券|红包雨|邀请好友|推荐有礼|下载APP|下载App|退订|" +
            "去使用|立即领取|点击参与"
    )

    private val WECHAT_PAY = Regex(
        "微信支付|支付凭证|已支付|支付成功|收款到账|收款成功|收款码|二维码收款|微信支付收款|转账已收|" +
            "微信转账|微信红包|红包已存入|已存入零钱|零钱到账|转账已收款|待收款通知"
    )

    private val SEG_SPLIT = Regex("[|｜\n\r\t]|[，,。;；]")
    private val HAS_AMOUNT = Regex("[¥￥]|元|[0-9]+\\.[0-9]{2}")
    private val BALANCE_LEAD = Regex(
        "^(可用余额|账户余额|当前余额|活期余额|余额|额度|剩余|结余|积分|优惠|立减|折扣|满减|抵扣|可用额度)"
    )

    private val AMOUNT_REGEXES = listOf(
        Regex("[¥￥]\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)"),
        Regex("(?:人民币|RMB|CNY)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)"),
        Regex("([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元"),
        Regex("(?:金额|实付|应付|支出|收入|付款|收款|消费|扣款|转入|转出|入账)[为:：]?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
    )
        private val DIRECTION_RULES: List<Pair<Regex, Direction>> = listOf(
        Regex("退款|退回|退票|退费|返现|返还") to Direction.INCOME,
        Regex("向你转账|转账给你|给你转账|请收款|待收款|待确认收款|待接收|收到红包|领取红包|领到红包|抢到红包|红包已存入|已存入零钱") to Direction.INCOME,
        Regex("(收到|领取|领到|抢到|已存入|已收下).{0,12}(红包|转账)") to Direction.INCOME,
        Regex("收款到账|收款成功|已收款|收款\\s*[¥￥]|收款[0-9]|微信支付收款|二维码收款|收款码") to Direction.INCOME,
        Regex("(红包|转账|零钱).{0,10}(已存入|已领取|已收下|已收|到账|入账)") to Direction.INCOME,
        Regex("(工资|薪资|奖金|绩效|利息|分红|收益|报销|返利|佣金).{0,6}(入账|到账|发放|已发|收入|代发)") to Direction.INCOME,
        Regex("收入|转入|存入|入账|到账|汇入|代发|收钱") to Direction.INCOME,
        Regex("已发出红包|发出红包|已发出转账|你已发出|发起转账") to Direction.EXPENSE,
        Regex("已支付|支付成功|付款成功|成功付款|支付了|已付款|付款给|向.{1,24}(?:付款|转账)|转账给|还款") to Direction.EXPENSE,
        Regex("消费|支出|扣款|扣费|代扣|自动扣款|转出|汇出|取现|取款|缴费|支付|付款|刷卡") to Direction.EXPENSE
    )

    private val TAIL = Regex("(?:尾号|末四位|末4位|卡号后四位)[为:：]?\\s*([0-9]{4})")

    private val MERCHANT_REGEXES = listOf(
        Regex("(?:收款方|收款商户|商户名称|商户全称|商户|付款给|付给)[:：]?\\s*([\\u4e00-\\u9fa5A-Za-z0-9·&\\-（）()]{2,20}?)(?=[，,。;；\\s|]|付款|支付|$)"),
        Regex("向\\s*([\\u4e00-\\u9fa5A-Za-z0-9·&\\-（）()]{2,20}?)\\s*(?:付款|转账|支付)"),
        Regex("在\\s*([\\u4e00-\\u9fa5A-Za-z0-9·&\\-（）()]{2,20}?)\\s*(?:消费|刷卡|支付|使用)")
    )
    private val CATEGORY_HINTS: List<Pair<String, List<String>>> = listOf(
        "餐饮" to listOf("餐", "饭", "面馆", "拉面", "火锅", "烧烤", "小吃", "咖啡", "奶茶", "茶饮", "饮品", "星巴克", "瑞幸", "库迪", "肯德基", "麦当劳", "汉堡", "必胜客", "外卖", "美团", "饿了么", "食堂", "面包", "烘焙", "甜品", "蛋糕", "零食", "早餐", "午餐", "晚餐", "夜宵", "水果"),
        "交通" to listOf("打车", "滴滴", "出行", "高德", "地铁", "公交", "铁路", "12306", "火车", "机票", "航空", "加油", "中石化", "中石油", "停车", "充电", "单车", "哈啰", "高速", "ETC", "出租", "网约车", "顺风车"),
        "购物" to listOf("淘宝", "天猫", "京东", "拼多多", "唯品会", "抖音", "商场", "百货", "服饰", "优衣库", "耐克", "阿迪", "超市", "便利店", "盒马", "山姆", "7-11", "罗森", "全家"),
        "日用" to listOf("日用", "纸巾", "洗护", "理发", "美发", "美容", "美甲", "快递", "洗衣", "家政", "鲜花", "宠物"),
        "娱乐" to listOf("电影", "影院", "游戏", "Steam", "会员", "视频", "音乐", "健身", "KTV", "酒吧", "演出", "门票", "旅游", "酒店", "民宿", "景区"),
        "医疗" to listOf("医院", "门诊", "挂号", "药房", "药店", "体检", "诊所", "医保", "疫苗"),
        "住房" to listOf("房租", "租金", "物业", "水费", "电费", "燃气", "维修", "装修", "房贷", "保洁"),
        "通讯" to listOf("话费", "流量", "宽带", "移动", "联通", "电信", "充值"),
        "教育" to listOf("学费", "课程", "培训", "书店", "图书", "考试", "网课", "文具"),
        "人情" to listOf("红包", "礼金", "随礼", "转账", "礼物", "请客", "份子"),
        "工资" to listOf("工资", "薪资", "代发", "奖金", "绩效"),
        "理财" to listOf("理财", "基金", "股票", "收益", "利息", "零钱通", "余额宝", "定期", "债券")
    )
    fun parse(rawText: String, channel: Channel, source: TxSource, occurredAt: Long): ParsedTx? {
        val text = rawText.replace(Regex("\\s+"), " ").trim()
        if (text.length < 5) return null
        if (NOISE.containsMatchIn(text)) return null
        if (channel == Channel.WECHAT && source == TxSource.NOTIFICATION && !WECHAT_PAY.containsMatchIn(text)) return null

        val cents = extractAmountCents(text) ?: return null
        val dir = detectDirection(text) ?: return null
        val merchant = extractMerchant(text)
        val tail = TAIL.find(text)?.groupValues?.get(1)
        val category = guessCategory(text + " " + (merchant ?: ""), dir)
        val key = sha1("$source|$channel|$cents|${merchant ?: ""}|${occurredAt / 60_000L}")
        return ParsedTx(cents, dir, channel, category, merchant, tail, occurredAt, source, text, key)
    }

    fun isWechatPayNotice(text: String): Boolean = WECHAT_PAY.containsMatchIn(text)

    fun looksLikeBankNotice(text: String): Boolean =
        Regex("尾号|账户|消费|支出|转入|转出|入账|汇款|取现|ATM|跨行|交易|收入").containsMatchIn(text)

    private fun extractAmountCents(text: String): Long? {
        val segments = text.split(SEG_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val withAmount = segments.filter { HAS_AMOUNT.containsMatchIn(it) }
        val pool = withAmount.ifEmpty { segments }
            .filterNot { BALANCE_LEAD.containsMatchIn(it) }
            .ifEmpty { withAmount.ifEmpty { segments } }
        val joined = pool.joinToString(" ")
        for (r in AMOUNT_REGEXES) {
            val m = r.find(joined) ?: continue
            val raw = m.groupValues[1].replace(",", "")
            val v = raw.toBigDecimalOrNull() ?: continue
            if (v.signum() <= 0) continue
            val cents = v.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
            if (cents in 1L..999_999_999L) return cents
        }
        return null
    }

    private fun detectDirection(text: String): Direction? {
        for ((regex, dir) in DIRECTION_RULES) if (regex.containsMatchIn(text)) return dir
        return null
    }

    private fun extractMerchant(text: String): String? {
        for (r in MERCHANT_REGEXES) {
            val m = r.find(text) ?: continue
            val raw = m.groupValues[1].trim().trim('：', ':', '-', ' ')
            if (raw.length < 2) continue
            if (raw.all { it.isDigit() }) continue
            if (raw == "微信支付" || raw == "支付宝") continue
            return raw
        }
        return null
    }

    fun guessCategory(text: String, direction: Direction): String {
        if (Regex("退款|退回|退费|退货").containsMatchIn(text)) return "退款"
        if (Regex("红包").containsMatchIn(text)) return "红包"
        if (Regex("转账").containsMatchIn(text)) return "转账"
        if (direction == Direction.INCOME && Regex("工资|薪资|代发").containsMatchIn(text)) return "工资"
        for ((cat, kws) in CATEGORY_HINTS) {
            if (kws.any { text.contains(it, ignoreCase = true) }) return cat
        }
        return if (direction == Direction.INCOME) "其他收入" else "其他支出"
    }

    private fun sha1(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ---------- 微信转账 / 微信红包 ----------

    private val WX_PENDING_HINTS = listOf(
        "[转账]", "[微信红包]", "[红包]", "微信红包", "微信转账", "待收款", "待确认收款",
        "请收款", "待接收", "已收款", "向你转账", "转账给你", "已发出红包", "收到红包",
        "红包已存入", "零钱到账"
    )

    private val WX_OUT_HINTS = listOf(
        "已发出", "发出红包", "发出转账", "你已发出", "转出", "转账给", "付款给", "发起转账"
    )

    fun parseWechatPending(rawText: String, occurredAt: Long): ParsedTx? {
        val text = rawText.replace("\n", " ").replace("\r", " ").replace("\t", " ").trim()
        if (text.length < 4) return null
        if (NOISE.containsMatchIn(text)) return null
        if (WX_PENDING_HINTS.none { text.contains(it) }) return null
        val isPacket = text.contains("红包")
        val isTransfer = text.contains("转账")
        if (!isPacket && !isTransfer) return null

        val known = extractAmountCents(text) ?: 0L
        val direction = if (WX_OUT_HINTS.any { text.contains(it) }) Direction.EXPENSE else Direction.INCOME
        val category = if (isPacket) "红包" else "转账"
        return ParsedTx(
            amountCents = known,
            direction = direction,
            channel = Channel.WECHAT,
            category = category,
            merchant = extractMerchant(text) ?: wechatContactOf(text),
            accountTail = null,
            occurredAt = occurredAt,
            source = TxSource.NOTIFICATION,
            rawText = text,
            dedupeKey = sha1("WX|" + text + "|" + (occurredAt / 60000L))
        )
    }

    private fun wechatContactOf(text: String): String? {
        val head = text.substringBefore(" | ").trim()
        if (head.length in 2..20 && head != "微信支付" && head != "微信" && !head.startsWith("[")) return head
        return null
    }
}
// ========== 三、数据库与仓库 ==========

@Entity(
    tableName = "tx",
    indices = [Index(value = ["dedupeKey"], unique = true)]
)
data class TxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val amountCents: Long,
    val direction: String,
    val channel: String,
    val category: String,
    val merchant: String? = null,
    val accountTail: String? = null,
    val note: String? = null,
    val occurredAt: Long,
    val source: String,
    val rawText: String? = null,
    val dedupeKey: String
)

fun ParsedTx.toEntity(): TxEntity = TxEntity(
    amountCents = amountCents,
    direction = direction.name,
    channel = channel.name,
    category = category,
    merchant = merchant,
    accountTail = accountTail,
    occurredAt = occurredAt,
    source = source.name,
    rawText = rawText,
    dedupeKey = dedupeKey
)

@Dao
interface TxDao {

    @Query("SELECT * FROM tx ORDER BY occurredAt DESC, id DESC")
    fun observeAll(): Flow<List<TxEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(tx: TxEntity): Long

    @Query("UPDATE tx SET amountCents = :cents WHERE id = :id")
    suspend fun setAmount(id: Long, cents: Long)

    @Delete
    suspend fun delete(tx: TxEntity)
}

@Database(entities = [TxEntity::class], version = 1, exportSchema = false)
abstract class LedgerDb : RoomDatabase() {
    abstract fun txDao(): TxDao

    companion object {
        fun create(context: Context): LedgerDb =
            Room.databaseBuilder(context.applicationContext, LedgerDb::class.java, "ledgercat.db")
                .fallbackToDestructiveMigration()
                .build()
    }
}
class LedgerRepository(private val dao: TxDao) {

    val transactions: Flow<List<TxEntity>> = dao.observeAll()

    suspend fun save(p: ParsedTx): Boolean = dao.insert(p.toEntity()) != -1L

    suspend fun saveEntity(e: TxEntity): Boolean = dao.insert(e) != -1L

    fun saveAsync(p: ParsedTx) {
        Ledger.scope.launch { runCatching { save(p) } }
    }

    suspend fun fillAmount(id: Long, cents: Long) = dao.setAmount(id, cents)

    suspend fun delete(tx: TxEntity) = dao.delete(tx)
}

object Ledger {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false
    private lateinit var repository: LedgerRepository
    val repo: LedgerRepository get() = repository

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            repository = LedgerRepository(LedgerDb.create(context).txDao())
            initialized = true
        }
    }
}

class LedgerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Ledger.init(this)
    }
}
// ========== 四、采集：通知监听 + 短信 ==========

class PaymentNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        Ledger.init(applicationContext)

        val notif = sbn.notification ?: return
        if (notif.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (notif.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val channel = channelOf(sbn.packageName) ?: return
        val extras = notif.extras ?: return

        val sb = StringBuilder()
        fun add(cs: CharSequence?) {
            if (!cs.isNullOrBlank()) sb.append(cs).append(" | ")
        }
        add(extras.getCharSequence(Notification.EXTRA_TITLE))
        add(extras.getCharSequence(Notification.EXTRA_TEXT))
        add(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        add(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        add(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { add(it) }
        add(notif.tickerText)

        val text = sb.toString().trimEnd(' ', '|')
        if (text.isBlank()) return
        if (channel == Channel.BANK && !PayParser.looksLikeBankNotice(text)) return

        var parsed = PayParser.parse(text, channel, TxSource.NOTIFICATION, sbn.postTime)
        if (parsed == null && channel == Channel.WECHAT) {
            parsed = PayParser.parseWechatPending(text, sbn.postTime)
        }
        if (parsed == null) return
        Ledger.repo.saveAsync(parsed)
    }

    private fun channelOf(pkg: String): Channel? = when (pkg) {
        "com.tencent.mm" -> Channel.WECHAT
        "com.eg.android.AlipayGphone" -> Channel.ALIPAY
        in BANK_PACKAGES -> Channel.BANK
        else -> null
    }

    companion object {
        val BANK_PACKAGES = setOf(
            "com.icbc",
            "com.chinamworld.main",
            "com.android.bankabc",
            "com.chinamworld.bocmbci",
            "cmb.pb",
            "com.bankcomm.Bankcomm",
            "com.yitong.mbank.psbc",
            "com.cgbchina.xpt",
            "com.unionpay",
            "com.ecitic.bank.mobile",
            "com.pingan.paces.ccms",
            "com.cebbank.mobile.cemb"
        )
    }
}

class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        Ledger.init(context.applicationContext)

        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        if (messages.isEmpty()) return

        val body = messages.joinToString("") { it.displayMessageBody ?: "" }
        val at = messages.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()
        if (body.isBlank()) return
        if (!PayParser.looksLikeBankNotice(body)) return

        val parsed = PayParser.parse(body, Channel.BANK, TxSource.SMS, at) ?: return

        val pending = goAsync()
        Ledger.scope.launch {
            try {
                Ledger.repo.save(parsed)
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }
}
// ========== 五、界面 ==========

private val IncomeColor = Color(0xFF12A594)
private val ExpenseColor = Color(0xFFE5484D)

private val dayHeaderFmt = SimpleDateFormat("M月d日 EEE", Locale.CHINA)
private val timeFmt = SimpleDateFormat("HH:mm", Locale.CHINA)
private val keyFmt = SimpleDateFormat("yyyyMMdd", Locale.CHINA)

private fun dayKey(ts: Long): String = keyFmt.format(Date(ts))

private fun money(cents: Long): String {
    val sign = if (cents < 0) "-" else ""
    val abs = kotlin.math.abs(cents)
    return "%s¥%d.%02d".format(sign, abs / 100, abs % 100)
}

private fun monthRange(): LongRange {
    val cal = Calendar.getInstance().apply {
        set(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val start = cal.timeInMillis
    cal.add(Calendar.MONTH, 1)
    return start until cal.timeInMillis
}

private fun isListenerEnabled(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ledger.init(applicationContext)
        setContent { LedgerTheme { LedgerScreen() } }
    }
}

@Composable
private fun LedgerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
        content = content
    )
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LedgerScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val rows by Ledger.repo.transactions.collectAsStateWithLifecycle(initialValue = emptyList())
    var permRefresh by remember { mutableIntStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<TxEntity?>(null) }
    var fillTarget by remember { mutableStateOf<TxEntity?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permRefresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val listenerOn = remember(permRefresh) { isListenerEnabled(context) }
    val smsOn = remember(permRefresh) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    }
    val smsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permRefresh++ }

    val range = remember { monthRange() }
    val monthRows = rows.filter { it.occurredAt in range }
    val expenseCents = monthRows.filter { it.direction == Direction.EXPENSE.name }.sumOf { it.amountCents }
    val incomeCents = monthRows.filter { it.direction == Direction.INCOME.name }.sumOf { it.amountCents }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("记账猫") },
                actions = {
                    IconButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }) { Icon(Icons.Default.Settings, contentDescription = "通知使用权设置") }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showAdd = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("记一笔") }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(top = 8.dp, bottom = 120.dp)
        ) {
            item { SummaryCard(incomeCents, expenseCents, monthRows.size) }
            item {
                PermissionCard(
                    listenerOn = listenerOn,
                    smsOn = smsOn,
                    onOpenListener = {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    onAskSms = { smsLauncher.launch(Manifest.permission.RECEIVE_SMS) }
                )
            }
            if (rows.isEmpty()) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "还没有记录。去微信/支付宝触发一条支付通知，或者点右下角手动记一笔。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
            val pendingCount = monthRows.count { it.amountCents == 0L }
            if (pendingCount > 0) {
                item(key = "pending_tip") {
                    Text(
                        "有 $pendingCount 笔转账/红包没带金额，点一下那条就能补上。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
                    )
                }
            }
            val grouped = monthRows.groupBy { dayKey(it.occurredAt) }
            grouped.forEach { (key, dayItems) ->
                item(key = "h_$key") {
                    val dayExpense = dayItems.filter { it.direction == Direction.EXPENSE.name }.sumOf { it.amountCents }
                    val dayIncome = dayItems.filter { it.direction == Direction.INCOME.name }.sumOf { it.amountCents }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            dayHeaderFmt.format(Date(dayItems.first().occurredAt)),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            buildString {
                                if (dayExpense > 0) append("支出 ").append(money(dayExpense)).append("  ")
                                if (dayIncome > 0) append("收入 ").append(money(dayIncome))
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
                items(dayItems, key = { it.id }) { tx ->
                    TxRow(
                        tx = tx,
                        onClick = { if (tx.amountCents == 0L) fillTarget = tx },
                        onLongClick = { deleteTarget = tx }
                    )
                }
            }
        }
    }
    if (showAdd) {
        AddDialog(
            onDismiss = { showAdd = false },
            onSave = { entity ->
                showAdd = false
                scope.launch { Ledger.repo.saveEntity(entity) }
            }
        )
    }

    deleteTarget?.let { tx ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除这条记录？") },
            text = { Text("${tx.merchant ?: tx.category}  ${money(tx.amountCents)}") },
            confirmButton = {
                TextButton(onClick = {
                    val t = tx
                    deleteTarget = null
                    scope.launch { Ledger.repo.delete(t) }
                }) { Text("删除", color = ExpenseColor) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }

    fillTarget?.let { tx ->
        FillAmountDialog(
            tx = tx,
            onDismiss = { fillTarget = null },
            onSave = { cents ->
                fillTarget = null
                scope.launch { Ledger.repo.fillAmount(tx.id, cents) }
            }
        )
    }
}
@Composable
private fun SummaryCard(incomeCents: Long, expenseCents: Long, count: Int) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(Modifier.padding(20.dp)) {
            Text("本月结余", style = MaterialTheme.typography.labelMedium)
            Text(
                money(incomeCents - expenseCents),
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                LabeledValue("支出", money(expenseCents), ExpenseColor)
                LabeledValue("收入", money(incomeCents), IncomeColor)
                LabeledValue("笔数", "${count} 笔", MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun LabeledValue(label: String, value: String, color: Color) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        Text(value, style = MaterialTheme.typography.titleMedium, color = color, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PermissionCard(
    listenerOn: Boolean,
    smsOn: Boolean,
    onOpenListener: () -> Unit,
    onAskSms: () -> Unit
) {
    if (listenerOn && smsOn) return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("自动记账还差一步", fontWeight = FontWeight.SemiBold)
            PermissionRow("通知使用权（抓微信 / 支付宝 / 银行 App 推送）", listenerOn, "去开启", onOpenListener)
            PermissionRow("短信权限（解析银行卡动账短信）", smsOn, "去授权", onAskSms)
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, action: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (granted) "OK" else "!")
        Spacer(Modifier.width(8.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (!granted) TextButton(onClick = onClick) { Text(action) }
    }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TxRow(tx: TxEntity, onClick: () -> Unit, onLongClick: () -> Unit) {
    val income = tx.direction == Direction.INCOME.name
    val pending = tx.amountCents == 0L
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tx.merchant?.takeIf { it.isNotBlank() } ?: tx.category,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(6.dp))
                Tag(tx.category)
                Spacer(Modifier.width(4.dp))
                Tag(Channel.valueOf(tx.channel).label)
            }
            Text(
                "${timeFmt.format(Date(tx.occurredAt))} · ${TxSource.valueOf(tx.source).label}" +
                    (tx.accountTail?.let { " · 尾号$it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            if (pending) "待补金额" else (if (income) "+" else "-") + money(tx.amountCents),
            color = if (pending) MaterialTheme.colorScheme.outline else if (income) IncomeColor else ExpenseColor,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun Tag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
@Composable
private fun FillAmountDialog(tx: TxEntity, onDismiss: () -> Unit, onSave: (Long) -> Unit) {
    var amountText by remember { mutableStateOf("") }
    val cents = remember(amountText) {
        val v = amountText.toBigDecimalOrNull() ?: return@remember 0L
        v.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong().coerceAtLeast(0L)
    }
    val income = tx.direction == Direction.INCOME.name
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (income) "这笔收入多少？" else "这笔支出多少？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "${tx.merchant ?: tx.category} · ${Channel.valueOf(tx.channel).label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { s -> amountText = s.filter { it.isDigit() || it == '.' }.take(10) },
                    label = { Text("金额") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = { TextButton(enabled = cents > 0, onClick = { onSave(cents) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun AddDialog(onDismiss: () -> Unit, onSave: (TxEntity) -> Unit) {
    var amountText by remember { mutableStateOf("") }
    var isIncome by remember { mutableStateOf(false) }
    var channel by remember { mutableStateOf(Channel.WECHAT) }
    var category by remember { mutableStateOf("餐饮") }
    var merchant by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val categories = listOf("餐饮", "交通", "购物", "日用", "娱乐", "医疗", "住房", "通讯", "教育", "人情", "红包", "转账", "工资", "理财", "其他")

    val cents = remember(amountText) {
        val v = amountText.toBigDecimalOrNull() ?: return@remember 0L
        v.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong().coerceAtLeast(0L)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("记一笔") },
        confirmButton = {
            TextButton(
                enabled = cents > 0,
                onClick = {
                    onSave(
                        TxEntity(
                            amountCents = cents,
                            direction = (if (isIncome) Direction.INCOME else Direction.EXPENSE).name,
                            channel = channel.name,
                            category = category,
                            merchant = merchant.trim().ifBlank { null },
                            note = note.trim().ifBlank { null },
                            occurredAt = System.currentTimeMillis(),
                            source = TxSource.MANUAL.name,
                            rawText = null,
                            dedupeKey = UUID.randomUUID().toString()
                        )
                    )
                }
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !isIncome, onClick = { isIncome = false }, label = { Text("支出") })
                    FilterChip(selected = isIncome, onClick = { isIncome = true }, label = { Text("收入") })
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { s -> amountText = s.filter { it.isDigit() || it == '.' }.take(10) },
                    label = { Text("金额") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("支付渠道", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(Channel.WECHAT, Channel.ALIPAY, Channel.BANK, Channel.CASH).forEach { c ->
                        FilterChip(selected = channel == c, onClick = { channel = c }, label = { Text(c.label) })
                    }
                }
                Text("分类", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    categories.forEach { c ->
                        FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c) })
                    }
                }
                OutlinedTextField(
                    value = merchant, onValueChange = { merchant = it },
                    label = { Text("商户（可选）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note, onValueChange = { note = it },
                    label = { Text("备注（可选）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    )
}
