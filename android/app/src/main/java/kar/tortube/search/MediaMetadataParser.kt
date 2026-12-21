package kar.tortube.search

import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.MagnetUri
import kar.tortube.search.domain.model.Torrent
import java.util.Locale

enum class VideoCodec(val label: String, val shortLabel: String) {
    AV1("AV1", "AV1"),
    H265("H.265 / HEVC", "H.265"),
    H264("H.264 / AVC", "H.264"),
    VP9("VP9", "VP9"),
}

enum class VideoResolution(val label: String) {
    UHD_4K("4K"),
    FHD_1080("1080p"),
    HD_720("720p"),
}

data class ParsedMediaMeta(
    val codec: VideoCodec? = null,
    val resolution: VideoResolution? = null,
    val isHdr: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeEnd: Int? = null,
    val seasonEpisodeLabel: String? = null,
    val isDub: Boolean = false,
    val isSub: Boolean = false,
    val isDualAudio: Boolean = false,
    val languages: List<String> = emptyList(),
) {
    fun badges(): List<String> = buildList {
        resolution?.let { add(it.label) }
        codec?.let { add(it.shortLabel) }
        if (isHdr) add("HDR")
    }

    fun audioSubBadges(): List<String> = buildList {
        if (isDualAudio) add("DUAL AUDIO")
        else if (isDub) add("DUB")
        if (isSub) add("SUB")
        languages.forEach { add(it) }
    }
}

object MediaMetadataParser {
    private val av1Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(av1|av01)(?:$|[\s._\-\]\)])""")
    private val h265Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(h\.?\s?265|x\.?265|hevc)(?:$|[\s._\-\]\)])""")
    private val h264Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(h\.?\s?264|x\.?264|avc)(?:$|[\s._\-\]\)])""")
    private val vp9Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(vp9|vp09)(?:$|[\s._\-\]\)])""")

    private val res4kRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(2160p|4k|uhd)(?:$|[\s._\-\]\)])""")
    private val res1080Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(1080p|1080i|fhd)(?:$|[\s._\-\]\)])""")
    private val res720Regex = Regex("""(?i)(?:^|[\s._\-\[\(])(720p)(?:$|[\s._\-\]\)])""")
    private val hdrRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(hdr|hdr10|hdr10\+|dolby[\s._]?vision|dovi|dv)(?:$|[\s._\-\]\)])""")

    // Season & Episode modern regexes (ordered most-specific -> general)
    // e.g. S01E05, S01E01-E12, S2 E04, S01.E05
    private val sxeRangeRegex = Regex("""(?i)(?:^|[\s._\-\[\(])s(\d{1,2})[\s._\-]?e(\d{1,4})(?:\s*[-~]\s*e?(\d{1,4}))?(?:$|[\s._\-\]\)])""")
    // e.g. 1x05, 02x14
    private val altSxERegex = Regex("""(?i)(?:^|[\s._\-\[\(])(\d{1,2})x(\d{1,4})(?:$|[\s._\-\]\)])""")
    // e.g. Season 2 Episode 10
    private val seasonWordEpWordRegex = Regex("""(?i)\bseason[\s._\-]?(\d{1,2})[\s._\-,]+(?:ep(?:isode)?|e)[\s._\-]?(\d{1,4})\b""")
    // e.g. S01-S04, Season 1-3, S02, Season 2
    private val seasonOnlyRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(?:s(\d{1,2})(?:\s*[-~]\s*s?(\d{1,2}))?|season[\s._\-]?(\d{1,2}))(?:$|[\s._\-\]\)])""")
    // e.g. EP1158, EP 1158, Episode 1158, E01, E1158 (bare E requires 2+ digits to avoid false positives like E1 in movie codes)
    private val episodeExplicitRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(?:ep(?:isode)?[\s._\-]?(\d{1,4})|e(\d{2,4}))(?:\s*[-~]\s*(?:ep?)?(\d{1,4}))?(?:$|[\s._\-\]\)])""")
    // Anime dash episode style: "One Piece - 1160 (1080p)", "Naruto - 045 [720p]"
    // Must NOT be followed by decimal (.8GB, .1), size/bitrate units, or appear on movie releases.
    private val animeDashEpisodeRegex = Regex("""(?i)\s-\s(\d{1,4})(?:\s*v\d)?(?=$|[\s\[\(])(?!\s*(?:gb|mb|kb|tb|kbps|mbps|fps|bit|hz|ch)\b)""")

    // Leading torrent site / domain prefixes (e.g. "www.1TamilMV.de - ", "www.5MovieRulz.company - ")
    // Stripped before language & episode parsing so site names like "1TamilMV" don't false-tag Kannada/English movies as Tamil.
    private val leadingDomainPrefixRegex = Regex(
        """(?i)^\s*(?:\[[^\]]*]\s*)?(?:https?://)?(?:www\.)?[a-z0-9\-]+\.(?:com|net|org|de|in|to|cc|co|io|me|tv|mv|ws|is|si|la|xyz|club|site|online|company|movies|pro|info|biz|uk|us|ru|pl|fr|es|it|nl|se|ch|at|be|cz|sk|hu|ro|bg|ua|by|kz|jp|kr|cn|tw|hk|sg|my|ph|id|vn|th|pk|bd|lk|np|mx|br|tr|gr|pt|fi|no|dk)\b[\s._\-|]*"""
    )
    // Technical size / bitrate / audio channel tokens stripped before episode matching
    private val techNumberNoiseRegex = Regex(
        """(?i)(?:\d+(?:\.\d+)?\s*(?:gb|mb|kb|tb|kbps|mbps|fps|bit|hz)\b|(?:ddp?|ac3|aac|dts|eac3|atmos|truehd|flac)[\s+._\-]*\d\.\d|\b[257]\.[01]\b|\([^)]*(?:kbps|aac|dd\+?|ac3|5\.1|2\.0|7\.1)[^)]*\))"""
    )
    // Strong movie release indicators (year + movie rip/format) to suppress bare anime dash-episode fallback
    private val movieReleaseRegex = Regex(
        """(?i)(?:\((?:19|20)\d{2}\)|\b(?:19|20)\d{2}\b).*(?:hdrip|bluray|blu[\s._\-]?ray|bdrip|brrip|dvdrip|hdcam|camrip|predvd|web[\s._\-]?dl|webrip|remux|movie)\b|\b(?:hdrip|bluray|blu[\s._\-]?ray|bdrip|brrip|dvdrip|hdcam|camrip|predvd)\b"""
    )

    // Dub / Sub / Dual Audio
    private val dualAudioRegex = Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(dual[\s._\-]?audio|multi[\s._\-]?audio)(?:$|[\s._\-\]\)\+\/,&|])""")
    private val dubRegex = Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(dub|dubbed|eng[\s._\-]?dub|english[\s._\-]?dub|hindi[\s._\-]?dub|tamil[\s._\-]?dub|telugu[\s._\-]?dub|kannada[\s._\-]?dub|malayalam[\s._\-]?dub)(?:$|[\s._\-\]\)\+\/,&|])""")
    private val subRegex = Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(sub|subbed|subs|esub|esubs|eng[\s._\-]?sub|eng[\s._\-]?subs|multi[\s._\-]?sub|multi[\s._\-]?subs|hardsub|softsub|subtitled|subsplease|erai[\s._\-]?raws|horriblesubs)(?:$|[\s._\-\]\)\+\/,&|])""")

    // Languages (matched on domain-stripped title with +, /, ,, &, | delimiters)
    private val langPatterns: List<Pair<String, Regex>> = listOf(
        "TAM" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(tamil|tam)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "KAN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(kannada|kan)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "TEL" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(telugu|tel)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "MAL" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(malayalam|mal)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "HIN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(hindi|hin)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "ENG" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(english|eng)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "MAR" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(marathi|mar)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "BEN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(bengali|bangla|ben)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "PUN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(punjabi|pun|pan)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "GUJ" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(gujarati|guj)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "JPN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(japanese|jap|jpn)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "KOR" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(korean|kor)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "SPA" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(spanish|esp|spa|latino|castellano)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "FRE" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(french|fre|fra|vff|vfq)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "GER" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(german|deutsch|ger|deu)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "ITA" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(italian|ita)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "RUS" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(russian|rus)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "POR" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(portuguese|por|pt[\s._\-]?br)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "CHN" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(chinese|mandarin|cantonese|chi|zho|cmn)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "ARA" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(arabic|ara)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "THA" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(thai|tha)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "IND" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(indonesian|ind)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "TUR" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(turkish|tur)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "POL" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(polish|pol)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "DUT" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(dutch|dut|nld)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "VIE" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(vietnamese|vie)(?:$|[\s._\-\]\)\+\/,&|])"""),
        "UKR" to Regex("""(?i)(?:^|[\s._\-\[\(\+\/,&|])(ukrainian|ukr)(?:$|[\s._\-\]\)\+\/,&|])"""),
    )

    private val isoLangToBadge: Map<String, String> = mapOf(
        "en" to "ENG", "eng" to "ENG",
        "ta" to "TAM", "tam" to "TAM",
        "kn" to "KAN", "kan" to "KAN",
        "te" to "TEL", "tel" to "TEL",
        "ml" to "MAL", "mal" to "MAL",
        "hi" to "HIN", "hin" to "HIN",
        "mr" to "MAR", "mar" to "MAR",
        "bn" to "BEN", "ben" to "BEN",
        "pa" to "PUN", "pan" to "PUN", "pun" to "PUN",
        "gu" to "GUJ", "guj" to "GUJ",
        "ja" to "JPN", "jpn" to "JPN",
        "ko" to "KOR", "kor" to "KOR",
        "es" to "SPA", "spa" to "SPA", "esp" to "SPA",
        "fr" to "FRE", "fre" to "FRE", "fra" to "FRE",
        "de" to "GER", "ger" to "GER", "deu" to "GER",
        "it" to "ITA", "ita" to "ITA",
        "ru" to "RUS", "rus" to "RUS",
        "pt" to "POR", "por" to "POR",
        "zh" to "CHN", "chi" to "CHN", "zho" to "CHN", "cmn" to "CHN", "yue" to "CHN",
        "ar" to "ARA", "ara" to "ARA",
        "th" to "THA", "tha" to "THA",
        "id" to "IND", "ind" to "IND",
        "tr" to "TUR", "tur" to "TUR",
        "pl" to "POL", "pol" to "POL",
        "nl" to "DUT", "dut" to "DUT", "nld" to "DUT",
        "vi" to "VIE", "vie" to "VIE",
        "uk" to "UKR", "ukr" to "UKR",
    )

    /**
     * Converts mpv audio track (lang, title) metadata into clean 3-letter language badge codes
     * (e.g. "kan" / "Kannada DD+ 5.1" -> "KAN", "tam" -> "TAM", "en" -> "ENG").
     */
    fun normalizeAudioTrackLanguages(tracks: List<Pair<String?, String?>>): List<String> {
        val out = LinkedHashSet<String>()
        for ((rawLang, rawTitle) in tracks) {
            val langTag = rawLang?.trim()?.lowercase(Locale.US)?.substringBefore('-')?.substringBefore('_')
            if (!langTag.isNullOrBlank() && langTag != "und" && langTag != "unk" && langTag != "zxx") {
                val mapped = isoLangToBadge[langTag] ?: langTag.take(3).uppercase(Locale.US)
                if (mapped.length in 2..4) out.add(mapped)
            }
            if (!rawTitle.isNullOrBlank()) {
                for ((code, regex) in langPatterns) {
                    if (regex.containsMatchIn(rawTitle)) out.add(code)
                }
            }
        }
        return out.toList()
    }

    private val nsfwTitleRegex = Regex(
        """(?i)(?:^|[\s._\-\[\(])(xxx|porn|porno|hentai|jav|nsfw|onlyfans|brazzers|bangbros|naughtyamerica|blacked|vixen|tushy|milf|blowjob|anal|gangbang|creampie|chaturbate|camgirl|sex[\s._]?tape|erotica|adult[\s._]?video|18\+)(?:$|[\s._\-\]\)])"""
    )

    private val videoSignalRegex = Regex(
        """(?i)(?:^|[\s._\-\[\(])(2160p|4k|uhd|1080p|1080i|720p|480p|h\.?\s?265|x\.?265|hevc|h\.?\s?264|x\.?264|avc|av1|av01|vp9|web[\s._\-]?dl|webrip|bluray|blu[\s._\-]?ray|bdrip|brrip|hdrip|dvdrip|hdtv|remux|camrip|hdcam|mkv|mp4|avi|mov|m4v|s\d{1,2}e\d{1,2}|season[\s._]?\d+|episode[\s._]?\d+|dual[\s._]?audio|multi[\s._]?sub|eng[\s._]?sub|subbed|dubbed)(?:$|[\s._\-\]\)])"""
    )

    private val nonVideoTitleRegex = Regex(
        """(?i)(?:^|[\s._\-\[\(])(repack|fitgirl|dodi|elamigos|codex|skidrow|plaza|tenoke|razor1911|empress|gog[\s._\-]?games?|crack|keygen|patch|portable|pre[\s._\-]?activated|multilingual|win64|win32|x64|x86|macos|android|apk|ios|ipa|linux|ubuntu|debian|ps4|ps5|xbox|nintendo|nsw|switch|romset|pc[\s._]?game|ebook|e[\s._\-]?book|audiobook|audio[\s._]?book|epub|mobi|pdf|cbz|cbr|flac|mp3|320kbps|discography|ost|soundtrack|album|exe|msi|dmg|iso)(?:$|[\s._\-\]\)])"""
    )

    val VIDEO_CATEGORIES: Set<Category> = setOf(
        Category.Movies,
        Category.Series,
        Category.Anime,
    )

    private val NON_VIDEO_CATEGORIES: Set<Category> = setOf(
        Category.Games,
        Category.Apps,
        Category.Music,
        Category.Books,
        Category.Porn,
    )

    fun isLikelyVideo(title: String, category: Category? = null): Boolean {
        if (category in VIDEO_CATEGORIES) return true
        if (category in NON_VIDEO_CATEGORIES) return false
        if (videoSignalRegex.containsMatchIn(title)) return true
        if (nonVideoTitleRegex.containsMatchIn(title)) return false
        return true
    }

    private val btihHexRegex = Regex("""(?i)xt=urn:btih:([0-9a-f]{40})""")
    private val btihBase32Regex = Regex("""(?i)xt=urn:btih:([a-z2-7]{32})""")

    fun parse(title: String): ParsedMediaMeta {
        val codec = when {
            av1Regex.containsMatchIn(title) -> VideoCodec.AV1
            h265Regex.containsMatchIn(title) -> VideoCodec.H265
            h264Regex.containsMatchIn(title) -> VideoCodec.H264
            vp9Regex.containsMatchIn(title) -> VideoCodec.VP9
            else -> null
        }
        val resolution = when {
            res4kRegex.containsMatchIn(title) -> VideoResolution.UHD_4K
            res1080Regex.containsMatchIn(title) -> VideoResolution.FHD_1080
            res720Regex.containsMatchIn(title) -> VideoResolution.HD_720
            else -> null
        }
        val isHdr = hdrRegex.containsMatchIn(title)

        // Strip leading website/domain prefixes (e.g. "www.1TamilMV.de - ") and technical numeric noise
        // so site names don't pollute languages and sizes/bitrates (e.g. "- 1.8GB", "- 192Kbps") don't match as episodes.
        val cleanTitle = leadingDomainPrefixRegex.replace(title, "").trim().ifBlank { title }
        val episodeSearchText = techNumberNoiseRegex.replace(cleanTitle, " ")

        // Extract Season & Episode
        var season: Int? = null
        var episode: Int? = null
        var episodeEnd: Int? = null
        var seasonEpisodeLabel: String? = null

        val sxe = sxeRangeRegex.find(episodeSearchText)
        if (sxe != null) {
            season = sxe.groupValues[1].toIntOrNull()
            episode = sxe.groupValues[2].toIntOrNull()
            episodeEnd = sxe.groupValues[3].toIntOrNull()
            seasonEpisodeLabel = buildString {
                if (season != null) append("S%02d".format(Locale.US, season))
                if (episode != null) {
                    append("E%02d".format(Locale.US, episode))
                    if (episodeEnd != null && episodeEnd > episode) {
                        append("-E%02d".format(Locale.US, episodeEnd))
                    }
                }
            }.ifBlank { null }
        } else {
            val alt = altSxERegex.find(episodeSearchText) ?: seasonWordEpWordRegex.find(episodeSearchText)
            if (alt != null) {
                season = alt.groupValues[1].toIntOrNull()
                episode = alt.groupValues[2].toIntOrNull()
                if (season != null && episode != null) {
                    seasonEpisodeLabel = "S%02dE%02d".format(Locale.US, season, episode)
                }
            } else {
                val sOnly = seasonOnlyRegex.find(episodeSearchText)
                if (sOnly != null) {
                    val s1 = (sOnly.groupValues[1].ifBlank { sOnly.groupValues[3] }).toIntOrNull()
                    val s2 = sOnly.groupValues[2].toIntOrNull()
                    season = s1
                    seasonEpisodeLabel = when {
                        s1 != null && s2 != null && s2 > s1 -> "S%02d-S%02d".format(Locale.US, s1, s2)
                        s1 != null -> "S%02d".format(Locale.US, s1)
                        else -> null
                    }
                } else {
                    val epExp = episodeExplicitRegex.find(episodeSearchText)
                    if (epExp != null) {
                        val e1 = (epExp.groupValues[1].ifBlank { epExp.groupValues[2] }).toIntOrNull()
                        val e2 = epExp.groupValues[3].toIntOrNull()
                        if (e1 != null && e1 !in 1900..2099) {
                            episode = e1
                            episodeEnd = e2
                            seasonEpisodeLabel = if (e2 != null && e2 > e1) {
                                "EP $e1-$e2"
                            } else {
                                "EP $e1"
                            }
                        }
                    } else if (!movieReleaseRegex.containsMatchIn(cleanTitle)) {
                        val dash = animeDashEpisodeRegex.find(episodeSearchText)
                        val e1 = dash?.groupValues?.getOrNull(1)?.toIntOrNull()
                        if (e1 != null && e1 !in 1900..2099 && e1 != 480 && e1 != 720 && e1 != 1080 && e1 != 2160) {
                            episode = e1
                            seasonEpisodeLabel = "EP $e1"
                        }
                    }
                }
            }
        }

        val isDualAudio = dualAudioRegex.containsMatchIn(cleanTitle)
        val isDub = dubRegex.containsMatchIn(cleanTitle)
        val isSub = subRegex.containsMatchIn(cleanTitle)
        val languages = langPatterns.mapNotNull { (code, regex) ->
            if (regex.containsMatchIn(cleanTitle)) code else null
        }.take(4)

        return ParsedMediaMeta(
            codec = codec,
            resolution = resolution,
            isHdr = isHdr,
            season = season,
            episode = episode,
            episodeEnd = episodeEnd,
            seasonEpisodeLabel = seasonEpisodeLabel,
            isDub = isDub,
            isSub = isSub,
            isDualAudio = isDualAudio,
            languages = languages,
        )
    }

    fun isNsfw(title: String, category: Category? = null): Boolean {
        if (category == Category.Porn) return true
        return nsfwTitleRegex.containsMatchIn(title)
    }

    fun extractInfoHash(magnet: String?): String? {
        if (magnet.isNullOrBlank()) return null
        btihHexRegex.find(magnet)?.groupValues?.getOrNull(1)?.let {
            return it.lowercase(Locale.US)
        }
        btihBase32Regex.find(magnet)?.groupValues?.getOrNull(1)?.let { b32 ->
            return base32ToHex(b32)
        }
        return null
    }

    private val releaseNoiseRegex = Regex(
        """(?i)(?:^|[\s._\-\[\(])(2160p|4k|uhd|1080p|720p|480p|360p|web[-_. ]?dl|web[-_. ]?rip|blu[-_. ]?ray|bdrip|brrip|hdrip|dvdrip|remux|hdtv|cam|ts|hdcam|x265|h\.?265|hevc|x264|h\.?264|avc|av1|vp9|xvid|10bit|8bit|hdr10\+?|hdr|dolby[ ._-]?vision|dovi|dv|atmos|truehd|dts[-_. ]?hd|ddp?5\.?1|aac2?\.?0?|ac3|flac|dual[ ._-]?audio|multi|proper|repack|extended|unrated|directors[ ._-]?cut|yts|yify|rarbg|eztv|ettv|tgx|galaxy(?:rg|tv)|qxr|psa|pahe|megusta|subsplease|erai-raws|horriblesubs)\b.*$""",
    )

    /**
     * Produces a normalized grouping key for a video title so multiple releases of the same
     * movie or episode (e.g., 4K HDR, 1080p H.265, 720p) collapse into one clean card.
     */
    fun canonicalTitleKey(title: String): String {
        val noBrackets = title.replace(Regex("""\[[^\]]*]"""), " ")
        val cut = releaseNoiseRegex.replace(noBrackets, " ")
        val normalized = cut
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
        return if (normalized.length >= 3) normalized else title.lowercase(Locale.US).trim()
    }

    /** Clean human-readable title stripped of noisy release/tracker suffixes. */
    fun cleanDisplayTitle(title: String): String {
        val noBrackets = title.replace(Regex("""^\s*\[[^\]]*]\s*"""), "")
        val cut = releaseNoiseRegex.replace(noBrackets, "")
            .replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '|', '(', ')')
        return if (cut.length >= 3) cut else title.trim()
    }

    fun stableTorrentId(torrent: Torrent): String {
        val magnet = (torrent.magnetUri as? MagnetUri.Available)?.value
        extractInfoHash(magnet)?.let { return it }
        return "${torrent.providerName}:${torrent.name.lowercase(Locale.US).trim()}"
    }

    private fun base32ToHex(input: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = input.uppercase(Locale.US)
        var buffer = 0
        var bitsLeft = 0
        val out = ByteArray(20)
        var idx = 0
        for (ch in clean) {
            val v = alphabet.indexOf(ch)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8 && idx < 20) {
                bitsLeft -= 8
                out[idx++] = ((buffer shr bitsLeft) and 0xFF).toByte()
            }
        }
        if (idx != 20) return null
        return out.joinToString("") { "%02x".format(it) }
    }
}
