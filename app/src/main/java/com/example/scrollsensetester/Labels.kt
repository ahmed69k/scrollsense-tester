package com.example.scrollsensetester

/**
 * The classifier's categories (LABELS in screen_classifier.py), in the same keys, so the user's
 * answer can be compared one-to-one with the classifier's result.
 */
object Labels {
    /** server key -> text shown on the rating popup */
    val ALL: List<Pair<String, String>> = listOf(
        "entertainment" to "Entertainment",
        "meme" to "Meme",
        "news" to "News",
        "political" to "Political",
        "advertisement" to "Ad",
        "health_content" to "Health",
        "sexual" to "Sexual",
        "violence" to "Violence",
        "substances" to "Drugs & alcohol",
        "gambling" to "Gambling",
    )

    /** Harmful (age-restricted) categories: choosing one of them marks the video as age-restricted. */
    val HARMFUL = setOf("sexual", "violence", "substances", "gambling")
}
