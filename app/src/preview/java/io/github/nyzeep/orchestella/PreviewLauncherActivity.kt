package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Only a clean launcher action crosses the external preview boundary. */
class PreviewLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
