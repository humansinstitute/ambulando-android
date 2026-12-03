package studio.otherstuff.ambulando.core.store

import studio.otherstuff.ambulando.core.chat.AdoptedConversation

/** A confirmed command materialises routing and canonical metadata in one store transaction. */
suspend fun StoreWriter.saveAdoptedConversation(conversation: AdoptedConversation) = write {
    writeMessages(listOf(conversation.message))
    writeThreads(listOf(conversation.thread))
}
