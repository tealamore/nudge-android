package com.tealamore.nudge.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.tealamore.nudge.R

/** Opens a task's page. Only ever a page on Asana's own site, whatever address came with the task. */
object AsanaLink {

    fun of(url: String?): Uri? = url?.let(Uri::parse)
        ?.takeIf { it.scheme == "https" && it.host == "app.asana.com" && it.userInfo == null }

    fun open(context: Context, page: Uri) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.no_browser, Toast.LENGTH_LONG).show()
        }
    }
}
