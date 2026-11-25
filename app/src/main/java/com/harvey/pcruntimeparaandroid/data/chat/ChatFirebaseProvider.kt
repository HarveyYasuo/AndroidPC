package com.harvey.pcruntimeparaandroid.data.chat

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase

/**
 * Inicializa una instancia dedicada de Firebase para el chat general compartido
 * con GamesPC, sin requerir `google-services.json` ni alterar las variantes de
 * compilación existentes de AndroidPC.
 */
object ChatFirebaseProvider {

    private const val CHAT_APP_NAME = "androidpc-general-chat"
    private const val CHAT_DATABASE_URL = "https://gamesogpc-default-rtdb.firebaseio.com"
    private const val CHAT_PROJECT_ID = "gamesogpc"
    private const val CHAT_APP_ID = "1:1028354208272:android:0588ef06bda9c3ed5a5095"
    private const val CHAT_API_KEY = "AIzaSyBb_hUcwv7rOUzpKN6Z6y9BKxKzqP3qx30"
    private const val CHAT_SENDER_ID = "1028354208272"

    @Volatile
    private var cachedReference: DatabaseReference? = null

    fun reference(context: Context): DatabaseReference {
        cachedReference?.let { return it }
        return synchronized(this) {
            cachedReference?.let { return@synchronized it }
            val appContext = context.applicationContext
            val existing = FirebaseApp.getApps(appContext).firstOrNull { it.name == CHAT_APP_NAME }
            val app = existing ?: FirebaseApp.initializeApp(
                appContext,
                FirebaseOptions.Builder()
                    .setApplicationId(CHAT_APP_ID)
                    .setApiKey(CHAT_API_KEY)
                    .setDatabaseUrl(CHAT_DATABASE_URL)
                    .setProjectId(CHAT_PROJECT_ID)
                    .setGcmSenderId(CHAT_SENDER_ID)
                    .build(),
                CHAT_APP_NAME,
            )
            FirebaseDatabase.getInstance(app, CHAT_DATABASE_URL).reference.also {
                cachedReference = it
            }
        }
    }
}
