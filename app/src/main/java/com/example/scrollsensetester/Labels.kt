package com.example.scrollsensetester

/**
 * The classifier's categories (LABELS / DISPLAY_NAMES in screen_classifier.py), in the same keys, so the
 * user's answer can be compared one-to-one with the classifier's result. Keep in sync with the server.
 */
object Labels {
    /** server key -> text shown on the rating popup */
    val ALL: List<Pair<String, String>> = listOf(
        "comedy" to "Comedy & Joke",
        "meme" to "Memes & Internet",
        "entertainment" to "Entertainment",
        "music" to "Music",
        "dance" to "Dance",
        "reaction" to "Reaction",
        "parody" to "Parody",
        "challenges" to "Challenges",
        "lifestyle" to "Lifestyle",
        "fashion" to "Fashion",
        "food_cooking" to "Food & Cooking",
        "travel" to "Travel",
        "nature" to "Nature",
        "sports" to "Sports",
        "stunts" to "Stunts & Feats",
        "gaming" to "Gaming & Virtual",
        "animation" to "Animation",
        "art_architecture" to "Art & Architecture",
        "diy_tutorials" to "DIY & Tutorials",
        "educational" to "Educational / News",
        "wellness_advice" to "Wellness & Advice",
        "podcast_interview" to "Podcast / Interview",
        "street_interview" to "Street Interview",
        "lists_compilations" to "Lists & Compilations",
        "mixed_media" to "Mixed Media",
        "promotion" to "Promotion / Ad",
        "political" to "Political",
        "sexual" to "Sexual",
        "violence" to "Violence",
        "substances" to "Drugs & alcohol",
        "gambling" to "Gambling",
        "other" to "Unclear / No content",
    )

    /** Harmful (age-restricted) categories: choosing one of them marks the video as age-restricted. */
    val HARMFUL = setOf("sexual", "violence", "substances", "gambling")
}
