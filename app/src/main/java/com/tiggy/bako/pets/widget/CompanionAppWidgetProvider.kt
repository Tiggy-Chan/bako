package com.tiggy.bako.pets.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.tiggy.bako.MainActivity
import com.tiggy.bako.R
import com.tiggy.bako.pets.PetBitmapCache
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.PetRepository
import com.tiggy.bako.pets.room.CompanionRoomStore

/**
 * Android Home Screen "Companion Room (伙伴小屋)" AppWidget showing the active character sprite,
 * truthful live status, and latest reply or quote; tapping opens Bako straight into Companion Room.
 */
class CompanionAppWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        PetRepository.ensureInitialized(context)
        CompanionRoomStore.ensureInitialized(context)
        appWidgetIds.forEach { widgetId ->
            updateSingleWidget(context, appWidgetManager, widgetId)
        }
    }

    companion object {
        fun requestRefresh(context: Context) {
            val ctx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CompanionAppWidgetProvider::class.java))
            if (ids.isEmpty()) return
            ids.forEach { id -> updateSingleWidget(ctx, mgr, id) }
        }

        private fun updateSingleWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_companion_room)
            val petState = PetRepository.state.value
            val pet = petState.activePet
            val live = petState.liveStatus

            val name = pet?.name ?: "Bako 娘"
            val statusLabel = when {
                live.hasPendingApproval -> "等待确认"
                live.mood == PetMood.Thinking -> "思考中"
                live.mood == PetMood.Working -> "运行中"
                live.mood == PetMood.Error -> "需处理"
                live.mood == PetMood.Happy -> "刚完成"
                else -> "待命"
            }
            val snippet = live.bubbleText?.takeIf { it.isNotBlank() }
                ?: live.lastAssistantSnippet?.takeIf { it.isNotBlank() }
                ?: pet?.quotes?.idle?.firstOrNull()
                ?: "点我进入伙伴小屋"

            views.setTextViewText(R.id.widget_pet_name, name)
            views.setTextViewText(R.id.widget_pet_status, statusLabel)
            views.setTextViewText(R.id.widget_pet_quote, snippet.take(64))

            if (pet != null) {
                val bmp = PetBitmapCache.loadBitmapSync(context, pet, pet.resolveSpriteRef(live.mood), maxSidePx = 220)
                if (bmp != null) {
                    views.setImageViewBitmap(R.id.widget_pet_avatar, bmp)
                }
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_OPEN_DOMAIN, "CompanionRoom")
            }
            val pending = PendingIntent.getActivity(
                context,
                widgetId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_companion_root, pending)
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
