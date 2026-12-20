package local.macdrop

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView

/** "Anna's Mac wants to share": the window to accept or decline. */
class AskActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.ask)
        findViewById<View>(R.id.accept).setOnClickListener { answer(true) }
        findViewById<View>(R.id.decline).setOnClickListener { answer(false) }
        show()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); show() }

    private fun id() = intent.getIntExtra("id", 0)

    private fun show() {
        if (!LinkService.isOpen(id())) return finish()
        LinkService.onAnswered = { if (it == id()) finish() }
        title = intent.getStringExtra("title")
        findViewById<TextView>(R.id.what).text = intent.getStringExtra("what")
    }

    private fun answer(yes: Boolean) { LinkService.answer(this, id(), yes); finish() }

    override fun onDestroy() { if (isFinishing) LinkService.onAnswered = null; super.onDestroy() }
}
