package com.lambliver.stallpos.ui

import android.app.Application
import android.os.Build
import android.util.Log
import com.lambliver.stallpos.BuildConfig
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import com.lambliver.stallpos.data.AppUiPreferences
import com.lambliver.stallpos.data.PosBackupSafAdapter
import com.lambliver.stallpos.data.PosCsvExportAdapter
import com.lambliver.stallpos.data.PosPersistSnapshot
import com.lambliver.stallpos.data.PosPersistence
import com.lambliver.stallpos.data.RoomPosPersistence
import com.lambliver.stallpos.data.CloudAccountManager
import com.lambliver.stallpos.data.CloudLifecycleException
import com.lambliver.stallpos.domain.*
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

class PosViewModel @JvmOverloads constructor(
    app: Application,
    posStore: PosPersistence = RoomPosPersistence(app),
) : AndroidViewModel(app) {

    internal val posStore: PosPersistence = posStore
    internal val appUiPrefs = AppUiPreferences(app)
    val hapticEnabledFlow = appUiPrefs.hapticEnabledFlow
    val soundEnabledFlow = appUiPrefs.soundEnabledFlow
    val extraLargeTextFlow = appUiPrefs.extraLargeTextFlow
    internal var backupReminderSnoozed = false
    val latestVersionTag = MutableStateFlow<String?>(null)
    val backupReminderVisible = MutableStateFlow(false)
    val checkDataMessage = MutableStateFlow<String?>(null)
    internal val posCheckoutInflight = AtomicBoolean(false)
    internal val posCsvExport = PosCsvExportAdapter()
    internal val posBackupSaf = PosBackupSafAdapter(posStore)

    /** 購物車唯一可寫來源；[PosUiState.cart] 為其投影。 */
    internal val posCartMemory = MutableStateFlow(PosCart())
    internal var posCartDebounceJob: Job? = null

    /** 上次執行庫存 clamp 時的目錄指紋；僅在目錄變更時重新 clamp。 */
    internal var lastCatalogClampKey: String? = null

    internal val posUiState = MutableStateFlow(PosUiState())
    /** 畫面唯一訂閱來源（商品、購物車、統計等皆由此組合）。 */
    val uiState: StateFlow<PosUiState> = posUiState.asStateFlow()

    internal val posToastChannel = Channel<PosToast>(Channel.BUFFERED)
    val toastFlow = posToastChannel.receiveAsFlow()

    internal val posCheckoutSuccessChannel = Channel<Unit>(Channel.BUFFERED)
    val checkoutSuccessFlow = posCheckoutSuccessChannel.receiveAsFlow()

    internal val posCsvShareUriChannel = Channel<String>(Channel.BUFFERED)
    val csvShareUriFlow = posCsvShareUriChannel.receiveAsFlow()

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = this@PosViewModel.flushCartToDisk()
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        viewModelScope.launch {
            try {
                posCartMemory.value = posStore.cartFlow.first()
                reconcileCartMemoryWithDisk()
            } catch (e: Throwable) {
                Log.e(LOG_TAG, "cart load failed", e)
                emitToast("購物車讀取失敗，請再開一次", PosToastSeverity.Error)
            }
            startObserving()
        }
        viewModelScope.launch {
            runCatching { posStore.snapshot.first() }
            refreshBackupReminder()
            refreshLatestVersion()
        }
    }

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        flushCartToDisk()
    }

    /** 單元測試用：從類別內部呼叫 protected [onCleared]。 */
    internal fun clearForTest() {
        onCleared()
    }

    fun onCheckoutClicked(
        pricing: CheckoutSheetPricingSnapshot,
        paymentMethod: PaymentMethod = PaymentMethod.CASH,
        tipAmount: Long = 0L,
    ) = onEvent(PosEvent.ConfirmCheckout(pricing, paymentMethod, tipAmount))

    fun onUndoClicked() = onEvent(PosEvent.UndoCheckout)

    fun onUpdateCart(productId: String, qty: Int) = onEvent(PosEvent.SetCartQty(productId, qty))

    fun onUpdateBundleCart(bundleId: String, qty: Int) = onEvent(PosEvent.SetBundleCartQty(bundleId, qty))

    fun onCheckoutCustomDigitsChange(digits: String) {
        posUiState.update { it.copy(checkoutCustomDigits = digits) }
    }

    fun onCheckoutDiscountRequested(amount: Long) {
        posUiState.update { it.copy(checkoutDiscountRequested = amount.coerceAtLeast(0L)) }
    }

    /** 主畫面按「結帳」：鎖定金額快照，供 BottomSheet 與 [PosEvent.ConfirmCheckout] 共用。 */
    fun beginCheckoutSheet() {
        val state = posUiState.value
        if (state.sync.checkoutLocked) {
            emitToastAsync(com.lambliver.stallpos.ui.pos.DEVICE_RETIRED_LOCK, PosToastSeverity.Error)
            return
        }
        if (state.sync.activeDeviceCount > 1 && cartHasTrackedStock(state)) {
            emitToastAsync(com.lambliver.stallpos.ui.pos.MULTI_DEVICE_STOCK_WARNING)
        }
        val snap = CheckoutSheetPricingSnapshot.lockedFrom(state)
        posUiState.update { it.copy(checkoutSheetSnapshot = snap) }
    }

    private fun cartHasTrackedStock(state: PosUiState): Boolean {
        val tracked = state.products.filter { it.stock != null }.associateBy { it.id }
        if (state.cart.products.any { (id, qty) -> qty > 0 && id in tracked }) return true
        return state.bundles.any { bundle ->
            (state.cart.bundles[bundle.id] ?: 0) > 0 && bundle.components.any { it.productId in tracked }
        }
    }

    fun dismissCheckoutSheet() {
        posUiState.update { it.copy(checkoutSheetSnapshot = null) }
    }

    fun onEvent(event: PosEvent) {
        when (event) {
            is PosEvent.SetCartQty -> setCartQty(event.productId, event.qty)
            is PosEvent.SetBundleCartQty -> setBundleCartQty(event.bundleId, event.qty)
            is PosEvent.AddProduct -> addProduct(event.name, event.price, event.categoryId, event.stock, event.cost)
            is PosEvent.UpdateProduct -> updateProduct(event.id, event.name, event.price, event.categoryId, event.stock, event.cost)
            is PosEvent.DeleteProduct -> deleteProduct(event.productId)
            is PosEvent.SetProductActive -> setProductActive(event.productId, event.active)
            is PosEvent.SetProductStock -> setProductStock(event.productId, event.stock)
            is PosEvent.AddCategory -> addCategory(event.name)
            is PosEvent.UpdateCategory -> updateCategory(event.id, event.name)
            is PosEvent.DeleteCategory -> deleteCategory(event.id)
            is PosEvent.AddBundle -> addBundle(event.name, event.price, event.categoryId, event.components)
            is PosEvent.UpdateBundle -> updateBundle(event.id, event.name, event.price, event.categoryId, event.components)
            is PosEvent.DeleteBundle -> deleteBundle(event.bundleId)
            is PosEvent.AddBundleCategory -> addBundleCategory(event.name)
            is PosEvent.UpdateBundleCategory -> updateBundleCategory(event.id, event.name)
            is PosEvent.DeleteBundleCategory -> deleteBundleCategory(event.id)
            is PosEvent.ConfirmCheckout -> confirmCheckout(event)
            is PosEvent.UndoCheckout -> undoCheckout()
            is PosEvent.ClearCart -> clearCart()
            is PosEvent.ShowDialog -> posUiState.update { it.copy(dialogState = event.state) }
            is PosEvent.DismissDialog -> posUiState.update { it.copy(dialogState = DialogState.None) }
            is PosEvent.ExportCsv -> exportCsv(event.target, event.blockedOnly)
            is PosEvent.ExportBackupJson -> exportBackupJson(event.target)
            is PosEvent.ImportBackupJson -> importBackupJson(event.target)
            is PosEvent.CreateMarketEvent -> createMarketEvent(event.name, event.type, event.location)
            is PosEvent.ChangeMarketEventStatus -> changeMarketEventStatus(event.eventId, event.status)
            is PosEvent.MoveInventory -> moveInventory(event)
            is PosEvent.CloseMarketEvent -> closeMarketEvent(event.eventId)
        }
    }

    fun setHapticEnabled(enabled: Boolean) {
        viewModelScope.launch { appUiPrefs.setHapticEnabled(enabled) }
    }

    fun setSoundEnabled(enabled: Boolean) {
        viewModelScope.launch { appUiPrefs.setSoundEnabled(enabled) }
    }

    fun setExtraLargeText(enabled: Boolean) {
        viewModelScope.launch { appUiPrefs.setExtraLargeText(enabled) }
    }

    fun snoozeBackupReminder() {
        backupReminderSnoozed = true
        backupReminderVisible.value = false
    }

    internal suspend fun signInWithGoogleIdToken(idToken: String, forceDevice: Boolean = false) {
        val room = posStore as? RoomPosPersistence ?: error("Google login requires Room persistence")
        try {
            val result = CloudAccountManager(getApplication(), room).signIn(idToken, forceDevice = forceDevice)
            if (result.additionalDevice) {
                clearCart()
                emitToast(com.lambliver.stallpos.ui.pos.MULTI_DEVICE_JOIN_TOAST, PosToastSeverity.Info)
                if (posUiState.value.products.any { it.stock != null }) {
                    posUiState.update { it.copy(dialogState = DialogState.MultiDeviceStockWarning) }
                }
            } else {
                emitToast("Google 雲端登入成功", PosToastSeverity.Info)
            }
        } catch (e: CloudLifecycleException) {
            Log.e(LOG_TAG, "Google cloud login blocked", e)
            val message = when (e.code) {
                "DEVICE_LIMIT" -> com.lambliver.stallpos.ui.pos.DEVICE_LIMIT_COPY
                "DEVICE_RETIRED" -> com.lambliver.stallpos.ui.pos.DEVICE_RETIRED_LOCK
                else -> "Google 雲端登入失敗：${e.message}"
            }
            emitToast(message, PosToastSeverity.Error)
        } catch (e: Throwable) {
            Log.e(LOG_TAG, "Google cloud login failed", e)
            emitToast("Google 雲端登入失敗：${e.message}", PosToastSeverity.Error)
        }
    }

    internal suspend fun reportGoogleSignInFailure(message: String?) {
        emitToast("Google 登入未完成：${message ?: "請稍後再試"}", PosToastSeverity.Error)
    }

    internal suspend fun diagnosticText(): String = buildDiagnosticText(
        appVersion = BuildConfig.VERSION_NAME,
        androidVersion = Build.VERSION.RELEASE,
        sync = posUiState.value.sync,
        info = posStore.diagnosticInfo(),
    )

    private fun startObserving() {
        viewModelScope.launch {
            var lastActiveDeviceCount = 0
            combine(posStore.snapshot, posCartMemory, posStore.syncStateFlow) { storeSnap, cart, sync ->
                storeSnap to buildUiState(storeSnap, cart, sync)
            }.collect { (storeSnap, newState) ->
                val count = newState.sync.activeDeviceCount
                if (lastActiveDeviceCount >= 1 && count > lastActiveDeviceCount) {
                    emitToast("${com.lambliver.stallpos.ui.pos.NEW_DEVICE_JOINED_TOAST}（目前 ${count} 支）")
                }
                if (count > 0) lastActiveDeviceCount = count
                posUiState.update { current ->
                    newState.copy(
                        dialogState = current.dialogState,
                        checkoutCustomDigits = current.checkoutCustomDigits,
                        checkoutDiscountRequested = current.checkoutDiscountRequested,
                        checkoutSheetSnapshot = current.checkoutSheetSnapshot,
                    )
                }
                maybeClampCartToStock(storeSnap)
            }
        }
    }

    private fun maybeClampCartToStock(storeSnap: PosPersistSnapshot) {
        val key = catalogClampKey(storeSnap.products, storeSnap.bundles)
        if (key == lastCatalogClampKey) return
        lastCatalogClampKey = key
        clampCartToStock()
    }

    private fun buildUiState(
        snap: PosPersistSnapshot,
        cart: PosCart,
        sync: SyncUiState,
    ): PosUiState {
        val todayKey = getTodayKey()
        val productPart = snap.products.sumOf { (cart.products[it.id] ?: 0).toLong() * it.price }
        val bundlePart = snap.bundles.sumOf { (cart.bundles[it.id] ?: 0).toLong() * it.price }
        val subtotal = productPart + bundlePart
        val effectiveSales = activeSales(snap.salesLog, snap.reversalLog)
        val todaySalesLog = effectiveSales.filter { it.dateKey == todayKey }

        return PosUiState(
            isLoading = false,
            products = snap.products.toImmutableList(),
            categories = snap.categories.toImmutableList(),
            bundles = snap.bundles.toImmutableList(),
            bundleCategories = snap.bundleCategories.toImmutableList(),
            cart = cart,
            totalSales = effectiveSales.sumOf { it.total + it.tipAmount },
            txCount = effectiveSales.size.toLong(),
            salesLog = snap.salesLog.toImmutableList(),
            reversalLog = snap.reversalLog.toImmutableList(),
            todaySalesLog = todaySalesLog.toImmutableList(),
            lastCheckout = snap.lastCheckout,
            events = snap.events.toImmutableList(),
            inventoryLevels = snap.inventoryLevels.toImmutableList(),
            sync = sync,
            subtotal = subtotal,
            todayKey = todayKey,
            todaySales = todaySalesLog.sumOf { it.total + it.tipAmount },
        )
    }

    private val dateFormatter = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN).apply { timeZone = TimeZone.getDefault() }
    }

    private fun getTodayKey(): String {
        val fmt = dateFormatter.get()
        return fmt.format(Date())
    }

    companion object {
        internal const val LOG_TAG = "PosPOS"
        internal const val CART_DEBOUNCE_MS = 2_000L

        internal fun catalogClampKey(products: List<Product>, bundles: List<Bundle>): String =
            buildString {
                products.forEach { append(it.id).append(':').append(it.stock).append(';') }
                append('|')
                bundles.forEach { append(it.id).append(';') }
            }

        private val currencyFmt = ThreadLocal.withInitial {
            NumberFormat.getCurrencyInstance(Locale.TAIWAN)
        }
        fun formatCurrency(amount: Long): String {
            val fmt = currencyFmt.get()
            return fmt.format(amount)
        }
    }
}

internal fun buildDiagnosticText(
    appVersion: String,
    androidVersion: String,
    sync: SyncUiState,
    info: com.lambliver.stallpos.data.SyncDiagnosticInfo,
): String = buildString {
    appendLine("StallPOS 回報資訊")
    appendLine("App version: $appVersion")
    appendLine("Android version: $androidVersion")
    appendLine("Device anonymous id: ${info.deviceId ?: "unknown"}")
    appendLine("Pending: ${sync.pendingCount}")
    appendLine("Blocked: ${sync.blockedCount}")
    appendLine("Last sync: ${info.lastSyncAtMillis?.let { Date(it) } ?: "never"}")
    appendLine("Recent request IDs: ${info.recentRequestIds.joinToString().ifEmpty { "none" }}")
    append("Recent error codes: ${info.recentErrorCodes.joinToString().ifEmpty { "none" }}")
}
