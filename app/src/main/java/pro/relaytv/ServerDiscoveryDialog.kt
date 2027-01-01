package pro.relaytv

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

internal class ServerDiscoveryDialog(
    context: Context,
    private val onAdd: (List<DiscoveredRelayTvServer>) -> Unit,
) : BottomSheetDialog(context, R.style.ThemeOverlay_RelayTV_BottomSheetDialog), NsdRelayTvScanner.Callback {
    init {
        setContentView(R.layout.bottom_sheet_discovery)
    }

    private val scanner = NsdRelayTvScanner(context)
    private val selection = DiscoverySelection(HostStore.loadHosts(context))
    private val content = checkNotNull(findViewById<View>(R.id.scanSheetRoot))
    private val results = content.findViewById<LinearLayout>(R.id.scanResults)
    private val rows = mutableMapOf<String, View>()
    private val status = content.findViewById<TextView>(R.id.scanStatus)
    private val message = content.findViewById<TextView>(R.id.scanMessage)
    private val progress = content.findViewById<View>(R.id.scanProgress)
    private val rescan = content.findViewById<MaterialButton>(R.id.scanAgain)
    private val toggleAll = content.findViewById<MaterialButton>(R.id.toggleAll)
    private val add = content.findViewById<MaterialButton>(R.id.addSelected)
    private val cancel = content.findViewById<MaterialButton>(R.id.scanCancel)

    init {
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        val bottomPadding = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottomPadding + bars.bottom)
            insets
        }
        cancel.setOnClickListener { dismiss() }
        add.setOnClickListener {
            val selected = selection.selected
            dismiss()
            if (selected.isNotEmpty()) onAdd(selected)
        }
        rescan.setOnClickListener { startScan() }
        toggleAll.setOnClickListener {
            selection.setAll(selection.servers.any { !selection.isSaved(it) && !selection.isSelected(it) })
            renderResults()
        }
        setOnShowListener { startScan() }
    }

    override fun onStop() {
        scanner.stop()
        super.onStop()
    }

    private fun startScan() {
        status.setText(R.string.scanning_lan)
        rescan.isVisible = false
        progress.visibility = View.VISIBLE
        message.isVisible = false
        onUpdate(emptyList())
        scanner.scan(callback = this)
    }

    override fun onUpdate(servers: List<DiscoveredRelayTvServer>) {
        if (!isShowing) return
        val previous = selection.servers
        selection.update(servers)
        renderResults(previous)
    }

    override fun onFinished(servers: List<DiscoveredRelayTvServer>) {
        if (!isShowing) return
        status.setText(R.string.discovery_complete)
        progress.visibility = View.INVISIBLE
        rescan.isVisible = true
        onUpdate(servers)
        when {
            selection.servers.isEmpty() -> message.setText(R.string.discovery_none)
            selection.servers.all(selection::isSaved) -> message.setText(R.string.discovery_all_saved)
            else -> return
        }
        message.isVisible = true
    }

    override fun onError(message: String) {
        if (!isShowing) return
        status.setText(R.string.discovery_failed)
        progress.visibility = View.INVISIBLE
        rescan.isVisible = true
        this.message.text = message
        this.message.isVisible = message.isNotBlank()
        updateActions()
    }

    private fun renderResults(previous: List<DiscoveredRelayTvServer> = emptyList()) {
        val servers = selection.servers
        val urls = servers.mapTo(mutableSetOf()) { it.baseUrl }
        for (url in rows.keys - urls) results.removeView(rows.remove(url))

        for ((index, server) in servers.withIndex()) {
            if (previous.getOrNull(index) == server) continue
            val row = rows.getOrPut(server.baseUrl) {
                layoutInflater.inflate(R.layout.item_discovered_server, results, false).also { results.addView(it) }
            }
            val saved = selection.isSaved(server)
            row.findViewById<TextView>(R.id.serverName).text = server.name
            row.findViewById<TextView>(R.id.serverAddress).text = server.baseUrl
            row.findViewById<TextView>(R.id.savedLabel).isVisible = saved
            val toggle = row.findViewById<MaterialSwitch>(R.id.serverToggle)
            toggle.isVisible = !saved
            if (saved) continue

            toggle.contentDescription = context.getString(R.string.discovery_toggle, server.name, server.baseUrl)
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = selection.isSelected(server)
            row.isActivated = toggle.isChecked
            toggle.setOnCheckedChangeListener { _, checked ->
                selection.setSelected(server, checked)
                row.isActivated = checked
                updateActions()
            }
            row.setOnClickListener { toggle.performClick() }
        }
        content.findViewById<View>(R.id.scanSummary).isVisible = servers.isNotEmpty()
        content.findViewById<TextView>(R.id.serverCount).text =
            context.resources.getQuantityString(R.plurals.discovery_count, servers.size, servers.size)
        updateActions()
    }

    private fun updateActions() {
        val available = selection.servers.count { !selection.isSaved(it) }
        val count = selection.servers.count(selection::isSelected)
        toggleAll.isVisible = available > 0
        toggleAll.setText(if (count == available) R.string.discovery_deselect_all else R.string.discovery_select_all)
        val done = available == 0 && rescan.isVisible
        cancel.isVisible = !done
        add.isEnabled = done || count > 0
        add.alpha = if (add.isEnabled) 1f else 0.45f
        add.text = when {
            done -> context.getString(android.R.string.ok)
            count == 0 -> context.getString(R.string.discovery_add_selected)
            else -> context.resources.getQuantityString(R.plurals.discovery_add, count, count)
        }
    }
}
