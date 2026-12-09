package com.ai.playtv.ui.sourceentry

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ArrayAdapter
import android.widget.EditText
import androidx.lifecycle.ViewModelProvider
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.widget.doAfterTextChanged
import com.ai.playtv.BuildConfig
import com.ai.playtv.R
import com.ai.playtv.SourcePreviewApplication
import com.ai.playtv.base.ui.loading.OperationLoadingController
import com.ai.playtv.base.ui.KeyboardController
import com.ai.playtv.base.ui.message.MessageController
import com.ai.playtv.base.util.pt
import com.ai.playtv.config.APP_UPDATE_REPOSITORY
import com.ai.playtv.databinding.ActivitySourceEntryBinding
import com.ai.playtv.di.viewModelFactory
import com.ai.playtv.model.bean.domain.library.LibraryCategory
import com.ai.playtv.model.contract.sourceentry.*
import com.ai.playtv.service.homecontent.HomeContentActions
import com.ai.playtv.service.homecontent.HomeContentLibrary
import com.ai.playtv.ui.BaseMviActivity
import com.ai.playtv.ui.embybrowse.EmbyBrowseActivity
import com.ai.playtv.ui.smb.SmbLibraryActivity
import com.ai.playtv.ui.smb.smbErrorMessage
import com.ai.playtv.ui.sourcebrowse.SourceBrowseActivity
import com.ai.playtv.ui.tvplayback.TvPlaybackActivity
import com.ai.playtv.ui.sourcesearch.SourceSearchActivity
import com.ai.playtv.view.loading.createOperationLoadingController
import com.example.appupdater.AppUpdater
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Home with library, source management, and app settings, plus search.
 * See docs/feature/source-library.md. The library shows a "by source" row and automatic
 * category shelves; the add-source page takes a repository link (typed, or sent from a phone over
 * the LAN) or an Emby or SMB server. The LAN receiver runs only while the repository-link form is visible.
 */
class SourceEntryActivity : BaseMviActivity<ActivitySourceEntryBinding, SourceEntryState, SourceEntryEvent,
    SourceEntryEffect, SourceEntryViewModel>(ActivitySourceEntryBinding::inflate) {
    private enum class HomeTab { LIBRARY, ADD, SETTINGS }
    private enum class AddKind { REPOSITORY, EMBY, SMB }
    private companion object {
        const val SAVED_TAB = "source_home_tab"
        const val SAVED_KIND = "source_home_add_kind"
        const val SAVED_SOURCE_FOCUS = "source_home_source_focus"
        const val QR_SIZE_PX = 320
    }
    override val viewModelClass = SourceEntryViewModel::class.java
    override fun createViewModelFactory(): ViewModelProvider.Factory = viewModelFactory(viewModelClass) {
        val app = application as SourcePreviewApplication
        SourceEntryViewModel(app.discoveryOwner, app.sourceHistory, app.embyServers, app.embyRepository,
            HomeContentLibrary(app.sourceHistory, app.playbackProgress), app.playbackProgress,
            app.smbServers, app.smbCredentials, applicationContext)
    }
    private lateinit var loading: OperationLoadingController
    private lateinit var messages: MessageController
    private lateinit var keyboard: KeyboardController
    private var serverKeyboards = emptyMap<EditText, KeyboardController>()
    private val serverFieldFocus = ViewTreeObserver.OnGlobalFocusChangeListener { previous, focused ->
        val field = focused as? EditText
        val next = field?.let(serverKeyboards::get)
        if (next != null && field?.text.isNullOrEmpty()) {
            next.showAfterLayout(requestFocus = false)
        } else {
            (previous as? EditText)?.let(serverKeyboards::get)?.hide()
        }
    }
    private val imeVisible: Boolean
        get() = ViewCompat.getRootWindowInsets(binding.root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    private var handledKey: Int? = null
    private var selectedTab = HomeTab.LIBRARY
    private var addKind = AddKind.REPOSITORY
    private var updatingTab = false
    private var resumed = false
    private var lastSourceFocus: String? = null
    private var renderedFirstSource: String? = null
    private var requestedCards: List<LibrarySourceCard>? = null
    private var requestedRows: List<LibraryRow>? = null
    private val requestedShelfItems = mutableMapOf<LibraryCategory, List<LibraryItemRow>>()
    private val covers by lazy { (application as SourcePreviewApplication).newLibraryCoverLoader() }
    private var renderedQrUrl: String? = null
    /** The local HTTP address the form is waiting to have confirmed; editing the address resets it. */
    private var embyConfirmFor: String? = null
    private var clearSmbPasswordOnSuccess = false
    private val lanPage: String by lazy { assets.open("lan_source_form.html").bufferedReader().use { it.readText() } }
    private val sourceAdapter = SourceHistoryAdapter(
        onSelect = { card ->
            when (card) {
                is LibrarySourceCard.Repository -> viewModel.onEvent(SourceEntryEvent.OpenHistory(card.row.id))
                is LibrarySourceCard.Emby -> viewModel.onEvent(SourceEntryEvent.OpenEmby(card.row.id))
                is LibrarySourceCard.SmbServer -> viewModel.onEvent(SourceEntryEvent.OpenSmb(card.host))
                is LibrarySourceCard.SmbFolder -> Unit
            }
        },
        onFocused = { lastSourceFocus = it },
    )
    private lateinit var shelves: Map<LibraryCategory, LibraryItemAdapter>
    private lateinit var libraryRows: LibraryRowsAdapter
    private lateinit var repositoryAdapter: ArrayAdapter<String>
    private var repositorySuggestions = emptyList<String>()
    /**
     * Back first closes suggestions or the keyboard. From a form field it returns to the selected
     * source option, then from the content to the current top tab.
     */
    private val homeBack = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                binding.sourceUrl.isPopupShowing -> binding.sourceUrl.dismissDropDown()
                imeVisible -> ((currentFocus as? EditText)?.let(serverKeyboards::get) ?: keyboard).hide()
                isAddInput(currentFocus) -> currentAddKindView().requestFocus()
                topBarHasFocus() -> {
                    isEnabled = false
                    try { onBackPressedDispatcher.onBackPressed() } finally { isEnabled = true }
                }
                else -> currentTabView().requestFocus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        selectedTab = HomeTab.entries.firstOrNull { it.name == savedInstanceState?.getString(SAVED_TAB) }
            ?: HomeTab.LIBRARY
        addKind = AddKind.entries.firstOrNull { it.name == savedInstanceState?.getString(SAVED_KIND) } ?: AddKind.REPOSITORY
        lastSourceFocus = savedInstanceState?.getString(SAVED_SOURCE_FOCUS)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && !openSharedSource(intent)) openHomeContentAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!openSharedSource(intent)) openHomeContentAction(intent)
    }

    private fun openSharedSource(intent: Intent?): Boolean {
        if (intent?.action != ShareSourceHandoff.ACTION) return false
        val url = ShareSourceHandoff.consume(intent.getStringExtra(ShareSourceHandoff.EXTRA_TOKEN))
        if (url == null) {
            messages.show(getString(R.string.s_tv_import_failed))
        } else {
            selectTab(HomeTab.ADD)
            selectKind(AddKind.REPOSITORY)
            binding.sourceUrl.setText(url)
            viewModel.onEvent(SourceEntryEvent.Submit(url))
        }
        return true
    }

    private fun openHomeContentAction(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        when (val action = intent.getStringExtra(HomeContentActions.EXTRA)) {
            HomeContentActions.SHARE_CODE -> {
                selectTab(HomeTab.ADD)
                focusRepositoryKind()
            }
            HomeContentActions.HISTORY -> {
                selectTab(HomeTab.LIBRARY)
                binding.historyTab.requestFocus()
            }
            HomeContentActions.SEARCH -> startActivity(Intent(this, SourceSearchActivity::class.java))
            HomeContentActions.CONTINUE_WATCHING, HomeContentActions.RECENT_CHANNEL, HomeContentActions.RECENT_SOURCE -> {
                selectTab(HomeTab.LIBRARY)
                viewModel.onEvent(SourceEntryEvent.OpenDesktopCard(action))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SAVED_TAB, selectedTab.name)
        outState.putString(SAVED_KIND, addKind.name)
        outState.putString(SAVED_SOURCE_FOCUS, lastSourceFocus)
        super.onSaveInstanceState(outState)
    }

    override fun initView() {
        loading = createOperationLoadingController(this)
        messages = MessageController(this)
        keyboard = KeyboardController(binding.sourceUrl)
        repositoryAdapter = ArrayAdapter(this, R.layout.item_source_preset, mutableListOf<String>())
        binding.sourceUrl.setAdapter(repositoryAdapter)
        onBackPressedDispatcher.addCallback(this, homeBack)
        // Moving through the field with the remote must not raise the keyboard over the page; OK on the
        // field (or on the "repository link" switch) opens it, leaving focus brings it down.
        binding.sourceUrl.setOnFocusChangeListener { _, focused ->
            if (!focused) keyboard.hide()
        }
        binding.sourceUrl.setOnClickListener { keyboard.showAfterLayout(requestFocus = false) }
        shelves = LibraryCategory.values().associateWith { category ->
            val kicker = getString(when (category) {
                LibraryCategory.MOVIE -> R.string.s_cover_kicker_movie
                LibraryCategory.SERIES -> R.string.s_cover_kicker_series
                else -> R.string.s_cover_kicker_other
            })
            LibraryItemAdapter(covers, category, kicker = kicker,
                requestDetails = { libraryRows.requestDetails() }, awaitIdle = { libraryRows.awaitIdle() },
                animateFocus = { libraryRows.animateFocus() }) {
                viewModel.onEvent(SourceEntryEvent.OpenItem(it.historyId, it.itemId))
            }
        }
        libraryRows = LibraryRowsAdapter(sourceAdapter, shelves)
        binding.libraryList.setNumColumns(1)
        // Lay out another screen of shelves before the first move into the series row.
        binding.libraryList.setExtraLayoutSpace(resources.displayMetrics.heightPixels)
        binding.libraryList.setItemViewCacheSize(3)
        binding.libraryList.itemAnimator = null
        binding.libraryList.adapter = libraryRows
        binding.historyTab.setOnFocusChangeListener { _, focused -> if (focused && !updatingTab) selectTab(HomeTab.LIBRARY) }
        binding.sourceTab.setOnFocusChangeListener { _, focused -> if (focused && !updatingTab) selectTab(HomeTab.ADD) }
        binding.settingsEntry.setOnFocusChangeListener { _, focused -> if (focused && !updatingTab) selectTab(HomeTab.SETTINGS) }
        binding.historyTab.setOnClickListener { selectTab(HomeTab.LIBRARY); binding.historyTab.requestFocusFromTouch() }
        binding.sourceTab.setOnClickListener { selectTab(HomeTab.ADD); focusRepositoryKind() }
        binding.searchTab.setOnClickListener { startActivity(Intent(this, SourceSearchActivity::class.java)) }
        binding.settingsEntry.setOnClickListener {
            selectTab(HomeTab.SETTINGS)
            binding.settingsPanel.checkUpdate.requestFocusFromTouch()
        }
        binding.settingsPanel.apply {
            appVersion.text = getString(R.string.s_settings_app_version, BuildConfig.VERSION_NAME)
            systemVersion.text = getString(R.string.s_settings_system_version, Build.VERSION.RELEASE)
            checkUpdate.setOnClickListener {
                AppUpdater.checkAndPrompt(this@SourceEntryActivity, APP_UPDATE_REPOSITORY) { message ->
                    if (selectedTab == HomeTab.SETTINGS) messages.show(getString(message))
                }
            }
        }
        binding.addSource.setOnClickListener { selectTab(HomeTab.ADD); focusRepositoryKind() }
        binding.kindRepo.setOnFocusChangeListener { _, focused -> if (focused) selectKind(AddKind.REPOSITORY) }
        binding.kindEmby.setOnFocusChangeListener { _, focused -> if (focused) selectKind(AddKind.EMBY) }
        binding.kindRepo.setOnClickListener { selectKind(AddKind.REPOSITORY); keyboard.showAfterLayout(requestFocus = true) }
        binding.kindEmby.setOnClickListener { selectKind(AddKind.EMBY); binding.embySection.serverAddress.requestFocus() }
        binding.kindSmb.setOnFocusChangeListener { _, focused -> if (focused) selectKind(AddKind.SMB) }
        binding.kindSmb.setOnClickListener {
            selectKind(AddKind.SMB)
            binding.smbSection.serverAddress.requestFocus()
        }
        val smb = binding.smbSection
        // The shared forms have the same field IDs. Exclude SMB drafts and passwords from view state.
        smb.root.setSaveFromParentEnabled(false)
        smb.serverAddress.setHint(R.string.s_smb_address)
        smb.serverUser.setHint(R.string.s_smb_user_optional)
        smb.serverPassword.setHint(R.string.s_smb_password_optional)
        val emby = binding.embySection
        serverKeyboards = listOf(emby.serverAddress, emby.serverUser, emby.serverPassword,
            smb.serverAddress, smb.serverUser, smb.serverPassword).associateWith(::KeyboardController)
        serverKeyboards.forEach { (field, controller) ->
            field.setOnClickListener { controller.showAfterLayout(requestFocus = false) }
        }
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener(serverFieldFocus)
        // A response can arrive after the user has started editing the next password.
        smb.serverPassword.doAfterTextChanged { clearSmbPasswordOnSuccess = false }
        smb.serverConnect.setOnClickListener {
            if (viewModel.uiState.value.smb.connecting) return@setOnClickListener
            clearSmbPasswordOnSuccess = true
            viewModel.onEvent(SourceEntryEvent.ConnectSmb(
                smb.serverAddress.text.toString(), smb.serverUser.text.toString(), smb.serverPassword.text.toString()))
        }
        binding.submit.setOnClickListener { viewModel.onEvent(SourceEntryEvent.Submit(binding.sourceUrl.text.toString())) }
        binding.lanRetry.setOnClickListener { updateLanReceiver(restart = true) }
        binding.embySection.serverConnect.setOnClickListener {
            val address = binding.embySection.serverAddress.text.toString()
            viewModel.onEvent(SourceEntryEvent.ConnectEmby(address, binding.embySection.serverUser.text.toString(),
                binding.embySection.serverPassword.text.toString(), confirmedLocalHttp = embyConfirmFor == address.trim()))
        }
        selectKind(addKind)
        selectTab(selectedTab)
        currentTabView().requestFocus()
        binding.root.doOnPreDraw { root ->
            root.post {
                if (!isDestroyed) (application as SourcePreviewApplication).sourceSearchIndex.prepareInBackground()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        libraryRows.setActive(selectedTab == HomeTab.LIBRARY && hasWindowFocus())
        updateLanReceiver()
    }

    override fun onPause() {
        resumed = false
        (currentFocus as? EditText)?.let(serverKeyboards::get)?.hide()
        libraryRows.setActive(false)
        updateLanReceiver()
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::keyboard.isInitialized) return super.dispatchKeyEvent(event)
        if (selectedTab == HomeTab.LIBRARY) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> libraryRows.onNavigation(event)
            }
        }
        if (event.action == KeyEvent.ACTION_UP && handledKey == event.keyCode) {
            handledKey = null
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || binding.sourceUrl.isPopupShowing) return super.dispatchKeyEvent(event)
        val current = currentFocus
        if (isAddInput(current) && imeVisible) return super.dispatchKeyEvent(event)
        // Up from the tab row reaches search. Down from search returns to the active tab.
        if (topBarHasFocus()) {
            val target: View? = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> when (current) {
                    binding.sourceTab -> binding.historyTab
                    binding.settingsEntry -> binding.sourceTab
                    binding.searchTab -> binding.settingsEntry
                    else -> current
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> when (current) {
                    binding.historyTab -> binding.sourceTab
                    binding.sourceTab -> binding.settingsEntry
                    binding.settingsEntry -> binding.searchTab
                    else -> current
                }
                KeyEvent.KEYCODE_DPAD_UP -> binding.searchTab
                KeyEvent.KEYCODE_DPAD_DOWN -> if (current === binding.searchTab) currentTabView() else null
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (current === binding.searchTab) return super.dispatchKeyEvent(event) else null
                else -> return super.dispatchKeyEvent(event)
            }
            if (event.repeatCount == 0) {
                if (target == null) enterSelectedTab() else if (target !== current) target.requestFocus()
            }
            handledKey = event.keyCode
            return true
        } else if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && isInside(current, binding.content)) {
            val target = when {
                selectedTab == HomeTab.ADD && current === firstAddInput() -> currentAddKindView()
                returnsToTabs(current) -> currentTabView()
                else -> null
            }
            if (target != null) {
                if (event.repeatCount == 0) target.requestFocus()
                handledKey = event.keyCode
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::libraryRows.isInitialized) libraryRows.setActive(resumed && hasFocus && selectedTab == HomeTab.LIBRARY)
    }

    private fun selectTab(tab: HomeTab) {
        updatingTab = true
        try {
            selectedTab = tab
            binding.historyTab.isSelected = tab == HomeTab.LIBRARY
            binding.sourceTab.isSelected = tab == HomeTab.ADD
            binding.settingsEntry.isSelected = tab == HomeTab.SETTINGS
            binding.historyPanel.visibility = if (tab == HomeTab.LIBRARY) View.VISIBLE else View.GONE
            binding.sourcePanel.visibility = if (tab == HomeTab.ADD) View.VISIBLE else View.GONE
            binding.settingsPanel.root.visibility = if (tab == HomeTab.SETTINGS) View.VISIBLE else View.GONE
        } finally {
            updatingTab = false
        }
        libraryRows.setActive(resumed && hasWindowFocus() && tab == HomeTab.LIBRARY)
        updateLanReceiver()
    }

    private fun selectKind(kind: AddKind) {
        addKind = kind
        binding.kindRepo.isSelected = kind == AddKind.REPOSITORY
        binding.kindEmby.isSelected = kind == AddKind.EMBY
        binding.repoSection.visibility = if (kind == AddKind.REPOSITORY) View.VISIBLE else View.GONE
        binding.kindSmb.isSelected = kind == AddKind.SMB
        binding.embySection.root.visibility = if (kind == AddKind.EMBY) View.VISIBLE else View.GONE
        binding.smbSection.root.visibility = if (kind == AddKind.SMB) View.VISIBLE else View.GONE
        updateLanReceiver()
    }

    /** The LAN receiver runs only while the repository-link form is on screen and the page is resumed. */
    private fun updateLanReceiver(restart: Boolean = false) {
        if (!::libraryRows.isInitialized) return
        val wanted = resumed && selectedTab == HomeTab.ADD && addKind == AddKind.REPOSITORY
        if (!wanted || restart) viewModel.onEvent(SourceEntryEvent.StopLanReceiver)
        if (wanted) viewModel.onEvent(SourceEntryEvent.StartLanReceiver(lanPage))
    }

    /** Content entry is allowed from any top-bar control, not only the library tab itself. */
    private fun topBarHasFocus(): Boolean =
        binding.historyTab.hasFocus() || binding.sourceTab.hasFocus() ||
            binding.settingsEntry.hasFocus() || binding.searchTab.hasFocus()

    private fun currentTabView(): View = when (selectedTab) {
        HomeTab.LIBRARY -> binding.historyTab
        HomeTab.ADD -> binding.sourceTab
        HomeTab.SETTINGS -> binding.settingsEntry
    }

    private fun currentAddKindView(): View = when (addKind) {
        AddKind.REPOSITORY -> binding.kindRepo
        AddKind.EMBY -> binding.kindEmby
        AddKind.SMB -> binding.kindSmb
    }

    private fun firstAddInput(): EditText = when (addKind) {
        AddKind.REPOSITORY -> binding.sourceUrl
        AddKind.EMBY -> binding.embySection.serverAddress
        AddKind.SMB -> binding.smbSection.serverAddress
    }

    private fun isAddInput(view: View?): Boolean = selectedTab == HomeTab.ADD &&
        (view === binding.sourceUrl || (view is EditText && view in serverKeyboards))

    private fun focusRepositoryKind() {
        selectKind(AddKind.REPOSITORY)
        // The remote and touch entry points land on the same option.
        if (!binding.kindRepo.requestFocus()) binding.kindRepo.requestFocusFromTouch()
    }

    private fun enterSelectedTab() {
        when {
            selectedTab == HomeTab.ADD -> focusRepositoryKind()
            selectedTab == HomeTab.SETTINGS -> binding.settingsPanel.checkUpdate.requestFocus()
            binding.historyEmpty.visibility == View.VISIBLE -> binding.addSource.requestFocus()
            libraryRows.currentList.isNotEmpty() -> {
                binding.libraryList.setSelectedPosition(0)
                binding.libraryList.post {
                    if (!isFinishing && !isDestroyed && selectedTab == HomeTab.LIBRARY && topBarHasFocus()) {
                        val holder = binding.libraryList.findViewHolderForAdapterPosition(0) as? LibraryRowsAdapter.Holder
                        val row = holder?.binding?.shelfRow
                        if (row != null && libraryRows.currentList.firstOrNull() is LibraryRow.Sources) {
                            val index = sourceAdapter.currentList.indexOfFirst { it.key == lastSourceFocus }.coerceAtLeast(0)
                            row.setSelectedPosition(index)
                            val item = row.findViewHolderForAdapterPosition(index)?.itemView
                            if (item == null || !item.requestFocus()) row.requestFocus()
                        } else if (row != null) row.requestFocus() else binding.libraryList.requestFocus()
                    }
                }
            }
        }
    }

    /** Up from the content's top edge goes back to the tabs. */
    private fun returnsToTabs(view: View?): Boolean = when {
        view == null -> false
        view === binding.settingsPanel.checkUpdate -> true
        view === binding.kindRepo || view === binding.kindEmby || view === binding.kindSmb || view === binding.addSource -> true
        selectedTab == HomeTab.LIBRARY ->
            binding.libraryList.findContainingViewHolder(view)?.bindingAdapterPosition == 0
        else -> false
    }

    private fun isInside(view: View?, ancestor: View): Boolean {
        var current = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun restoreInput() {
        keyboard.hide(clearFocus = true)
        if (!binding.submit.requestFocus()) currentTabView().requestFocus()
        viewModel.onEvent(SourceEntryEvent.ClearError)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::keyboard.isInitialized && event.actionMasked == MotionEvent.ACTION_DOWN && binding.sourceUrl.hasFocus()) {
            val bounds = Rect()
            if (binding.sourceUrl.getGlobalVisibleRect(bounds) && !bounds.contains(event.rawX.toInt(), event.rawY.toInt())) {
                restoreInput()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        binding.root.viewTreeObserver.removeOnGlobalFocusChangeListener(serverFieldFocus)
        serverKeyboards.values.forEach(KeyboardController::close)
        binding.sourceUrl.dismissDropDown()
        if (::keyboard.isInitialized) keyboard.close()
        binding.libraryList.adapter = null
        covers.close()
        super.onDestroy()
    }

    override fun render(state: SourceEntryState) {
        if (repositorySuggestions != state.repositorySuggestions) {
            repositorySuggestions = state.repositorySuggestions
            repositoryAdapter.clear()
            repositoryAdapter.addAll(repositorySuggestions)
        }
        renderLibrary(state)
        renderLan(state)
        renderEmby(state.emby)
        renderSmb(state.smb)
        loading.render(state.loadingId, getString(R.string.s_tv_import_loading), true) { viewModel.onEvent(SourceEntryEvent.Cancel(it)) }
        binding.status.text = when (state.error) {
            "EMPTY" -> getString(R.string.s_tv_import_empty)
            "PARTIAL_EMPTY" -> getString(R.string.s_tv_import_partial_empty)
            "CLOUD" -> getString(R.string.s_tv_import_cloud)
            "WEBSITE" -> getString(R.string.s_tv_import_website)
            "RATE_LIMIT" -> getString(R.string.s_tv_import_rate_limit)
            "HTTP_403" -> getString(R.string.s_tv_http_forbidden)
            "REQUIRED" -> getString(R.string.s_tv_import_required)
            "HISTORY_FAILED" -> getString(R.string.s_tv_history_failed)
            "FAILED" -> getString(R.string.s_tv_import_failed)
            "DESKTOP_GONE" -> getString(R.string.s_home_card_unavailable)
            else -> ""
        }
    }

    private fun renderLibrary(state: SourceEntryState) {
        if (state.historyLoading) binding.historyLoading.showLoading(getString(R.string.s_tv_history_loading))
        else binding.historyLoading.hide()
        if (state.historyLoading) return
        val cards = buildList {
            state.history.forEach { add(LibrarySourceCard.Repository(it)) }
            state.embyServers.forEach { add(LibrarySourceCard.Emby(it)) }
            state.smbServers.forEach { add(LibrarySourceCard.SmbServer(it)) }
        }
        val firstKey = cards.firstOrNull()?.key
        if (requestedCards != cards) {
            requestedCards = cards
            sourceAdapter.submitList(cards) {
                if (isDestroyed) return@submitList
                // Keep a newly used source fully visible unless the user is moving through the row.
                val sourceRow = (binding.libraryList.findViewHolderForAdapterPosition(0) as? LibraryRowsAdapter.Holder)
                    ?.takeIf { it.rowKey == "sources" }?.binding?.shelfRow
                if (firstKey != renderedFirstSource && sourceRow?.hasFocus() != true) {
                    libraryRows.resetSourcePosition()
                    sourceRow?.selectedPosition = 0
                }
                renderedFirstSource = firstKey
            }
        }
        val empty = !state.historyFailed && cards.isEmpty()
        binding.historyEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.libraryContainer.visibility = if (empty) View.GONE else View.VISIBLE
        binding.historyMessage.text = if (state.historyFailed) getString(R.string.s_tv_history_failed) else ""
        binding.historyMessage.visibility = if (state.historyFailed) View.VISIBLE else View.GONE
        val byCategory = state.shelves.associateBy { it.category }
        shelves.forEach { (category, adapter) ->
            val items = byCategory[category]?.items.orEmpty()
            if (requestedShelfItems[category] != items) {
                requestedShelfItems[category] = items
                adapter.submitList(items)
            }
        }
        val rows = buildList<LibraryRow> {
            if (cards.isNotEmpty()) add(LibraryRow.Sources(cards.size))
            LibraryCategory.values().forEach { category ->
                if (!byCategory[category]?.items.isNullOrEmpty()) add(LibraryRow.Category(category))
            }
        }
        if (requestedRows != rows) {
            requestedRows = rows
            libraryRows.submitList(rows)
        }
    }

    private fun renderLan(state: SourceEntryState) {
        val url = state.lanUrl
        binding.lanAddress.text = url?.removePrefix("http://") ?: ""
        binding.lanWaiting.setText(when {
            url != null -> R.string.s_add_waiting
            state.lanUnavailable -> R.string.s_add_lan_unavailable
            else -> R.string.s_add_lan_starting
        })
        binding.lanRetry.visibility = if (url == null && state.lanUnavailable) View.VISIBLE else View.GONE
        binding.lanMethods.alpha = if (url != null) 1f else 0.45f
        if (url != renderedQrUrl) {
            renderedQrUrl = url
            binding.lanQr.setImageBitmap(url?.let(::qrCode))
        }
    }

    private fun renderEmby(form: EmbyFormState) {
        embyConfirmFor = form.confirmHttpFor
        // Stay enabled while connecting: disabling the focused button would drop focus to the top bar.
        // The ViewModel ignores repeated presses until the attempt finishes.
        binding.embySection.serverConnect.alpha = if (form.connecting) 0.6f else 1f
        binding.embySection.serverConnect.setText(when {
            form.connecting -> R.string.s_emby_connecting
            form.confirmHttpFor != null -> R.string.s_emby_connect_http
            else -> R.string.s_emby_connect
        })
        binding.embySection.serverStatus.setTextColor(getColor(if (form.connectedName != null) R.color.tv_preview_positive else R.color.tv_preview_error))
        binding.embySection.serverStatus.text = when {
            form.connectedName != null -> getString(R.string.s_emby_connected, form.connectedName)
            form.error == "REQUIRED" -> getString(R.string.s_emby_error_required)
            form.error == "INVALID_ADDRESS" -> getString(R.string.s_emby_error_address)
            form.error == "HTTP_CONFIRM" -> getString(R.string.s_emby_confirm_http)
            form.error == "HTTP_PUBLIC" -> getString(R.string.s_emby_error_http)
            form.error == "UNREACHABLE" -> getString(R.string.s_emby_error_unreachable)
            form.error == "CREDENTIALS" -> getString(R.string.s_emby_error_credentials)
            form.error == "STORAGE" -> getString(R.string.s_emby_error_storage)
            form.error != null -> getString(R.string.s_emby_error_response)
            else -> ""
        }
    }

    private fun renderSmb(form: SmbFormState) {
        val formView = binding.smbSection
        if (!form.connecting && clearSmbPasswordOnSuccess) {
            clearSmbPasswordOnSuccess = false
            if (form.connectedHost != null) formView.serverPassword.text.clear()
        }
        formView.serverConnect.alpha = if (form.connecting) 0.6f else 1f
        formView.serverConnect.setText(if (form.connecting) R.string.s_emby_connecting else R.string.s_emby_connect)
        formView.serverStatus.setTextColor(getColor(
            if (form.connectedHost != null) R.color.tv_preview_positive else R.color.tv_preview_error))
        formView.serverStatus.text = when {
            form.connectedHost != null -> getString(R.string.s_smb_connected, form.connectedHost)
            form.error != null -> getString(smbErrorMessage(form.error.orEmpty()))
            else -> ""
        }
    }

    /** Black-on-white QR of the LAN page address; the white tile around it is the quiet zone. */
    private fun qrCode(value: String): Bitmap? = runCatching {
        val bits = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, QR_SIZE_PX, QR_SIZE_PX)
        val pixels = IntArray(bits.width * bits.height) { index ->
            if (bits.get(index % bits.width, index / bits.width)) Color.BLACK else Color.WHITE
        }
        Bitmap.createBitmap(pixels, bits.width, bits.height, Bitmap.Config.RGB_565)
    }.getOrNull()

    override fun handleEffect(effect: SourceEntryEffect) {
        when (effect) {
            SourceEntryEffect.ServerForbidden -> messages.show(getString(R.string.s_tv_http_forbidden))
            is SourceEntryEffect.OpenHistory -> startActivity(Intent(this, SourceBrowseActivity::class.java)
                .putExtra(SourceBrowseActivity.EXTRA_HISTORY_ID, effect.id))
            is SourceEntryEffect.OpenPlayer -> startActivity(Intent(this, TvPlaybackActivity::class.java)
                .putExtra(TvPlaybackActivity.EXTRA_SESSION_ID, effect.sessionId))
            is SourceEntryEffect.OpenItem -> startActivity(Intent(this, TvPlaybackActivity::class.java)
                .putExtra(TvPlaybackActivity.EXTRA_HISTORY_ID, effect.historyId)
                .putExtra(TvPlaybackActivity.EXTRA_ITEM_ID, effect.itemId)
                .apply { if (effect.startMs > 0) putExtra(TvPlaybackActivity.EXTRA_START_MS, effect.startMs) })
            is SourceEntryEffect.LanReceived -> {
                binding.sourceUrl.setText(effect.url)
                messages.show(getString(R.string.s_add_received))
            }
            is SourceEntryEffect.OpenSmb -> startActivity(Intent(this, SmbLibraryActivity::class.java)
                .putExtra(SmbLibraryActivity.EXTRA_HOST, effect.host))
            is SourceEntryEffect.OpenEmby -> startActivity(Intent(this, EmbyBrowseActivity::class.java)
                .putExtra(EmbyBrowseActivity.EXTRA_SERVER_ID, effect.id))
        }
    }
}
