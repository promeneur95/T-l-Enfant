package fr.promeneur.telenfant

/** Décisions sur les zones et la qualité des positions, sans dépendance à Android (faciles à tester). */
object ZoneLogic {
    /** Au-delà, une position est trop vague pour conclure sur une zone. */
    const val MAX_ACCURACY = 100f
    private const val EXIT_MARGIN = 50f

    class Near(val name: String, val dist: Float, val radius: Int)

    /**
     * Zone où se trouve le téléphone ("" = aucune), ou null si la position ne permet pas de conclure.
     * En bordure ou dans le doute, on garde la zone précédente [before].
     */
    fun decide(before: String?, zones: List<Near>, accuracy: Float): String? {
        if (accuracy <= 0f || accuracy > MAX_ACCURACY) return null
        val current = zones.firstOrNull { it.name == before }
        if (current != null && current.dist <= current.radius + maxOf(EXIT_MARGIN, accuracy)) return before
        zones.filter { it.dist + accuracy / 2 <= it.radius }.minByOrNull { it.dist }?.let { return it.name }
        // Jamais déterminée et en bordure d'une zone : on attend une position plus nette
        if (before == null && zones.any { it.dist - accuracy <= it.radius }) return null
        return ""
    }

    /** Vérifications nécessaires avant d'annoncer un changement : un départ à tort inquiète plus qu'une arrivée. */
    fun confirmations(now: String) = if (now.isEmpty()) 2 else 1

    /** Position nettement moins précise qu'une autre reçue il y a moins de 2 minutes : à ignorer. */
    fun isWorse(prevAccuracy: Float, prevTime: Long, accuracy: Float, time: Long) =
        accuracy > 50f && accuracy > prevAccuracy * 2 && time - prevTime < 2 * 60_000L
}
