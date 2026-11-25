package com.harvey.pcruntimeparaandroid.data.chat

import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Gestiona la presencia en línea en el nodo `presence` compartido con GamesPC.
 * Solo mantiene la suscripción activa mientras el chat se observa en pantalla.
 */
class PresenceManager(
    databaseReference: DatabaseReference,
    private val anonymousIdManager: AnonymousIdManager,
) {
    private val presenceRef = databaseReference.child("presence")

    fun observeOnlineUsers(): Flow<Set<String>> = callbackFlow {
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val users = buildSet {
                    for (child in snapshot.children) {
                        child.key?.let(::add)
                    }
                }
                trySend(users)
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(emptySet())
            }
        }
        presenceRef.addValueEventListener(listener)
        awaitClose { presenceRef.removeEventListener(listener) }
    }

    fun goOnline() {
        val uniqueId = anonymousIdManager.getAnonymousId()
        val userStatusRef = presenceRef.child(uniqueId)
        userStatusRef.setValue(System.currentTimeMillis())
        userStatusRef.onDisconnect().removeValue()
    }

    fun goOffline() {
        val uniqueId = anonymousIdManager.getAnonymousId()
        presenceRef.child(uniqueId).removeValue()
    }
}
