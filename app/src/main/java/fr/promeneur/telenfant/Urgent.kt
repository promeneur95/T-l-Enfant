package fr.promeneur.telenfant

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Message urgent d'un parent (SMS « #urgent … ») : affiché en plein écran, écran allumé,
 * avec une sonnerie forte même en vibreur. Le parent est prévenu par SMS quand l'enfant a lu.
 */
class UrgentActivity : Activity() {
    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_TEXT = "text"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val from = intent.getStringExtra(EXTRA_NAME) ?: ""
        val number = intent.getStringExtra(EXTRA_NUMBER) ?: ""
        val text = intent.getStringExtra(EXTRA_TEXT) ?: ""

        val root = Ui.vertical(this, 24).apply {
            setBackgroundColor(0xFFB71C1C.toInt())
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(Ui.space(this, 40))
        root.addView(Ui.text(this, "🚨 Message urgent" + (if (from.isBlank()) "" else "\nde $from"), 28f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val message = Ui.text(this, text, 30f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER
            background = Ui.rounded(Color.WHITE, Ui.dp(context, 20).toFloat())
            setPadding(Ui.dp(context, 20), Ui.dp(context, 28), Ui.dp(context, 20), Ui.dp(context, 28))
        }
        root.addView(ScrollView(this).apply { addView(message) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
            topMargin = Ui.dp(this@UrgentActivity, 24)
            bottomMargin = Ui.dp(this@UrgentActivity, 24)
        })
        root.addView(Ui.button(this, "✅  J'ai lu", Ui.GREEN, 26f) {
            Ringer.stop()
            val app = applicationContext
            val time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
            Thread { SmsStore.send(app, number, "${Alerts.name(app)} a lu votre message urgent a $time.", visible = false) }.start()
            finish()
        }, LinearLayout.LayoutParams(MATCH_PARENT, Ui.dp(this, 88)))
        root.addView(Ui.space(this, 16))
        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { /* le message reste affiché jusqu'à « J'ai lu » */ }
}
