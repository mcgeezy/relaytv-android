package pro.relaytv

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException

internal class ServerPickerRows(
    private val container: LinearLayout,
    private val onPick: (RelayHost) -> Unit,
    private val onEdit: (RelayHost) -> Unit,
    private val onRemove: (RelayHost) -> Unit,
) {
    private val context = container.context
    private val checks = mutableListOf<Call>()

    fun clear() {
        checks.forEach { it.cancel() }
        checks.clear()
        container.removeAllViews()
    }

    fun show(hosts: List<RelayHost>, activeId: String?) {
        clear()
        for (host in hosts) {
            val row = LayoutInflater.from(context).inflate(R.layout.item_server_picker_choice, container, false)
            row.isActivated = host.id == activeId
            row.clipToOutline = true
            row.findViewById<TextView>(R.id.serverName).text = host.name
            row.findViewById<TextView>(R.id.serverAddress).text = host.baseUrl
            row.findViewById<View>(R.id.serverActive).isVisible = row.isActivated
            row.findViewById<View>(R.id.serverToken).isVisible = host.apiToken.isNotBlank()
            row.setOnClickListener { onPick(host) }
            val actions = row.findViewById<View>(R.id.serverActions)
            actions.contentDescription = context.getString(R.string.server_actions, host.name)
            actions.setOnClickListener { showActions(it, host) }
            container.addView(row)
            checkHealth(row, host)
        }
    }

    private fun showActions(anchor: View, host: RelayHost) {
        val dark = ContextThemeWrapper(context, R.style.ThemeOverlay_RelayTV_ServerMenu)
        PopupMenu(dark, anchor).apply {
            menu.add(R.string.action_edit).setOnMenuItemClickListener {
                onEdit(host)
                true
            }
            menu.add(R.string.action_remove).setOnMenuItemClickListener {
                onRemove(host)
                true
            }
            show()
        }
    }

    private fun checkHealth(row: View, host: RelayHost) {
        val status = row.findViewById<TextView>(R.id.serverStatus)
        val dot = row.findViewById<View>(R.id.serverStatusDot)

        fun render(label: Int, color: Int) {
            val tint = context.getColor(color)
            dot.backgroundTintList = ColorStateList.valueOf(tint)
            status.setTextColor(tint)
            status.setText(label)
        }

        render(R.string.status_checking, R.color.relaytv_text_secondary)
        val call = Net.client.newCall(Net.get(host.baseUrl.trimEnd('/') + "/health"))
        checks.add(call)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(false)

            override fun onResponse(call: Call, response: Response) {
                complete(response.use { it.isSuccessful })
            }

            private fun complete(online: Boolean) {
                row.post {
                    if (!checks.remove(call)) return@post
                    if (online) render(R.string.status_online, R.color.relaytv_status_online)
                    else render(R.string.status_offline, R.color.relaytv_status_offline)
                }
            }
        })
    }
}
