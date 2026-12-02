package com.lambliver.stallpos.data

import com.lambliver.stallpos.domain.*

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.io.StringWriter

/**
 * SAF 寫入銷售 CSV（與結帳邏輯無關的 I／O + 格式化）。
 */
class PosCsvExportAdapter {

    suspend fun writeBlockedSalesCsv(
        resolver: ContentResolver,
        uri: Uri,
        sales: List<SaleRecord>,
        reversedSaleIds: Set<String>,
        errorCodes: Map<String, String?>,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val output = resolver.openOutputStream(uri) ?: error("無法開啟輸出串流")
            output.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write("\uFEFF")
                writeBlockedSalesCsvTo(writer, sales, reversedSaleIds, errorCodes)
            }
        }
    }

    suspend fun writeSalesCsv(
        resolver: ContentResolver,
        uri: Uri,
        todayKey: String,
        salesLog: List<SaleRecord>,
        reversalLog: List<SaleReversal>,
        products: List<Product>,
        bundles: List<Bundle>,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            resolver.openOutputStream(uri)?.use { os ->
                os.write("\uFEFF".toByteArray(Charsets.UTF_8))
                BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8)).use { writer ->
                    writePosSalesCsvTo(
                        writer,
                        todayKey,
                        salesLog,
                        reversalLog,
                        products,
                        bundles,
                    )
                }
            } ?: error("無法開啟輸出串流")
        }
    }
}

internal fun writeBlockedSalesCsvTo(
    writer: BufferedWriter,
    sales: List<SaleRecord>,
    reversedSaleIds: Set<String>,
    errorCodes: Map<String, String?>,
) {
    writer.write("收據,時間（UTC）,裝置,已收金額,作廢狀態,同步代碼")
    writer.newLine()
    for (sale in sales.sortedByDescending { it.tsMillis }) {
        val receipt = safeCsvText(sale.receiptNumber ?: sale.id)
        val time = java.time.Instant.ofEpochMilli(sale.tsMillis)
        val device = safeCsvText(sale.deviceId.orEmpty())
        val status = if (sale.id in reversedSaleIds) "已作廢" else "未作廢"
        val code = safeCsvText(errorCodes[sale.id].orEmpty())
        writer.write("$receipt,$time,$device,${sale.total + sale.tipAmount},$status,$code")
        writer.newLine()
    }
}

private fun safeCsvText(value: String): String {
    val first = value.trimStart().firstOrNull()
    val escaped = value.replace("\"", "\"\"")
    val prefix = if (first in listOf('=', '+', '-', '@')) "'" else ""
    return "\"$prefix$escaped\""
}


/**
 * 逐行寫入，避免 `buildString { log.forEach }` 產生單一巨型字串與多次中間分配。
 * 單元測試可透過 [buildPosSalesCsv] 仍取得完整字串。
 */
internal fun writePosSalesCsvTo(
    writer: BufferedWriter,
    todayKey: String,
    log: List<SaleRecord>,
    reversals: List<SaleReversal>,
    prods: List<Product>,
    bundles: List<Bundle>,
) {
    val effectiveSales = activeSales(log, reversals)
    val totalSales = effectiveSales.sumOf { it.total + it.tipAmount }
    val todaySales = effectiveSales.filter { it.dateKey == todayKey }.sumOf { it.total + it.tipAmount }
    val pm = prods.associateBy { it.id }
    val bm = bundles.associateBy { it.id }
    fun escape(s: String) = "\"${s.replace("\"", "\"\"")}\""
    writer.write("資料夾,欄位,數值/明細")
    writer.newLine()
    writer.write("報表,累積總額,$totalSales")
    writer.newLine()
    writer.write("報表,累積筆數,${effectiveSales.size}")
    writer.newLine()
    writer.write("報表,今日營收($todayKey),$todaySales")
    writer.newLine()
    writer.write("報表,CSV明細,有效交易")
    writer.newLine()
    writer.newLine()
    writer.write("時間戳,日期,付款方式,小計,折扣,總額,小費,購買明細")
    writer.newLine()
    effectiveSales.forEach { r ->
        val details = formatSaleRecordDetailsForCsv(r, pm, bm)
        val payLabel = r.paymentMethod.displayName
        writer.write("${r.tsMillis},${r.dateKey},${escape(payLabel)},${r.subtotal},${r.discount},${r.total},${r.tipAmount},${escape(details)}")
        writer.newLine()
    }
}

internal fun buildPosSalesCsv(
    todayKey: String,
    log: List<SaleRecord>,
    reversals: List<SaleReversal>,
    prods: List<Product>,
    bundles: List<Bundle>,
): String {
    val sw = StringWriter()
    BufferedWriter(sw).use { writer ->
        writePosSalesCsvTo(writer, todayKey, log, reversals, prods, bundles)
    }
    return sw.toString()
}

internal fun formatSaleRecordDetailsForCsv(r: SaleRecord, pm: Map<String, Product>, bm: Map<String, Bundle>): String {
    val buf = StringBuilder()
    if (r.checkoutLines.isNotEmpty()) {
        buf.append(
            r.checkoutLines.joinToString(";") { line ->
                when (line) {
                    is SaleCheckoutLine.Product ->
                        "${line.displayName ?: pm[line.productId]?.name ?: "已刪除商品"}x${line.qty}"
                    is SaleCheckoutLine.Bundle ->
                        "${line.displayName ?: bm[line.bundleId]?.name ?: "套組"}x${line.qty}"
                }
            },
        )
    } else {
        val legacyP = r.cartSnapshot.entries.joinToString(";") {
            "${pm[it.key]?.name ?: "已刪除商品"}x${it.value}"
        }
        buf.append(legacyP)
        if (r.bundleCartSnapshot.isNotEmpty()) {
            if (legacyP.isNotEmpty()) buf.append(";")
            buf.append(
                r.bundleCartSnapshot.entries.joinToString(";") {
                    "${bm[it.key]?.name ?: "套組"}x${it.value}"
                },
            )
        }
    }
    if (r.stockDeductions.isNotEmpty()) {
        if (buf.isNotEmpty()) buf.append(" ")
        buf.append(
            "|展開:" + r.stockDeductions.entries.joinToString(";") {
                "${pm[it.key]?.name ?: it.key}x${it.value}"
            },
        )
    }
    return buf.toString()
}
