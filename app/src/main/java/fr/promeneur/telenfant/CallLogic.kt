package fr.promeneur.telenfant

/** Tri des messages d'appel, sans dépendance à Android (facile à tester). */
object CallLogic {
    class Msg(val type: String, val call: String)

    /**
     * Côté enfant, au démarrage : appel à prendre parmi les messages reçus, du plus ancien au plus récent.
     * C'est la dernière offre qui n'a pas déjà été raccrochée, ou null s'il n'y en a pas (encore).
     */
    fun pick(msgs: List<Msg>): String? {
        val over = msgs.filter { it.type == "end" }.map { it.call }.toSet()
        return msgs.lastOrNull { it.type == "offer" && it.call.isNotEmpty() && it.call !in over }?.call
    }

    /** Offre plus récente que l'appel en cours : le parent a rappelé. */
    fun newer(current: String, offered: String) =
        (offered.toLongOrNull() ?: 0L) > (current.toLongOrNull() ?: 0L)
}
