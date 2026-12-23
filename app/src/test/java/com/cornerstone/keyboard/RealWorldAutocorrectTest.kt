package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Comprehensive everyday phone typing & autocorrect quality suite. */
class RealWorldAutocorrectTest {

    private fun loadEngine(): PredictionEngine {
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
        return PredictionEngine().also { it.loadFromLines(wordFile.readLines(), bigramFile.readLines()) }
    }

    @Test
    fun fixesHighFrequencyEverydayTyposAndContractions() {
        val engine = loadEngine()
        val cases = listOf(
            "hte" to "the", "tge" to "the", "teh" to "the", "adn" to "and", "nad" to "and",
            "taht" to "that", "thta" to "that", "htat" to "that", "tht" to "that",
            "tihs" to "this", "thsi" to "this", "yuo" to "you", "oyu" to "you",
            "waht" to "what", "wht" to "what", "wiht" to "with", "wtih" to "with",
            "fomr" to "from", "rfom" to "from", "wnat" to "want", "haev" to "have",
            "jsut" to "just", "jstu" to "just", "knwo" to "know", "konw" to "know",
            "liek" to "like", "cna" to "can", "becasue" to "because", "becuase" to "because",
            "realy" to "really", "rlealy" to "really", "alwyas" to "always",
            "shoudl" to "should", "shoud" to "should", "woudl" to "would", "coudl" to "could",
            "peopel" to "people", "poeple" to "people", "sometihng" to "something",
            "everthing" to "everything", "definitly" to "definitely", "definately" to "definitely",
            "probabl" to "probably", "probaly" to "probably", "tomorw" to "tomorrow",
            "tomorow" to "tomorrow", "compltly" to "completely", "immediatly" to "immediately",
            "keybord" to "keyboard", "keybaord" to "keyboard", "keybard" to "keyboard",
            "messgae" to "message", "phoen" to "phone", "wrking" to "working",
            "rember" to "remember", "happend" to "happened", "suprise" to "surprise",
            "dont" to "don't", "cant" to "can't", "wont" to "won't", "didnt" to "didn't",
            "doesnt" to "doesn't", "isnt" to "isn't", "arent" to "aren't", "wasnt" to "wasn't",
            "havent" to "haven't", "im" to "I'm", "ive" to "I've", "ill" to "I'll", "id" to "I'd",
            "thats" to "that's", "youre" to "you're", "theyre" to "they're", "whats" to "what's",
            "lets" to "let's", "don" to "don't", "haven" to "haven't",
            "lt" to "it", "lf" to "if",
            "imgoing" to "I'm going", "idont" to "I don't", "dontknow" to "don't know",
            "cantwait" to "can't wait", "illbe" to "I'll be", "itsnot" to "it's not",
            "inbthe" to "in the", "goingvto" to "going to",
            "alot" to "a lot", "aswell" to "as well", "atleast" to "at least",
            "inthe" to "in the", "ofcourse" to "of course",
        )
        val misses = mutableListOf<String>()
        for ((typed, expected) in cases) {
            val got = engine.suggest(typed, previousWord = null, autoCorrectEnabled = true).autoCorrectWord
            if (got != expected) {
                misses.add("$typed -> got=$got expected=$expected")
            }
        }
        assertTrue("Missed autocorrect cases:\n${misses.joinToString("\n")}", misses.isEmpty())
    }

    @Test
    fun retroactiveContractionAndSpatialRepairWorksSafely() {
        val engine = loadEngine()
        assertEquals("it's", engine.findRetroactiveCorrection(null, "its", "not"))
        assertEquals("it's", engine.findRetroactiveCorrection(null, "its", "broken"))
        assertNull(engine.findRetroactiveCorrection("in", "its", "way"))
        assertEquals("we'll", engine.findRetroactiveCorrection(null, "well", "be"))
        assertNull(engine.findRetroactiveCorrection("very", "well", "done"))
        assertEquals("we're", engine.findRetroactiveCorrection(null, "were", "going"))
        assertNull(engine.findRetroactiveCorrection("they", "were", "going"))
        assertEquals("let's", engine.findRetroactiveCorrection(null, "lets", "go"))
        assertNull(engine.findRetroactiveCorrection("he", "lets", "go"))
        assertEquals("talking", engine.findRetroactiveCorrection("even", "taking", "about"))
        assertNull(engine.findRetroactiveCorrection("am", "taking", "care"))
    }

    @Test
    fun slangCasualProfanityAndTechWordsArePreservedAndBoosted() {
        val engine = loadEngine()
        val keep = listOf(
            "typing", "swiping", "texting", "garbage", "overhaul", "inaccurate",
            "annoying", "frustrating", "useless", "honestly", "basically",
            "fuck", "fucking", "shit", "damn", "bullshit", "asshole", "crappy",
            "bro", "bruh", "lol", "lmao", "nah", "yep", "yup", "yeah", "yea",
            "gonna", "wanna", "gotta", "lemme", "gimme", "imma", "tryna", "prolly",
            "idk", "tbh", "ngl", "btw", "omw", "brb", "gtg", "nvm", "irl", "rn", "af", "fr",
            "oof", "ugh", "meh", "ty", "np", "gg", "ez", "dev", "devs", "repo", "repos",
            "gpu", "cpu", "fps", "adb", "jank", "janky", "laggy", "lowkey", "deadass", "ls",
            "doordash", "ubereats", "venmo", "whatsapp", "netflix", "macbook", "wayland",
            "lmk", "wdym", "wyd", "wya", "hmu", "idc", "abt", "bc", "tmr", "otw", "ur",
            "tldr", "asap", "wfh", "json", "yaml", "html", "css", "sql", "git", "vpn", "llm",
            "apk", "ime", "kush", "cortana",
        )
        for (word in keep) {
            val res = engine.suggest(word, previousWord = null, autoCorrectEnabled = true)
            assertNull("Expected '$word' to NOT be autocorrected (got ${res.autoCorrectWord})", res.autoCorrectWord)
        }
    }

    @Test
    fun recoversTwoEditLongWordTyposViaPrefixBucketsWithoutHardcodedShortcuts() {
        val engine = loadEngine()
        val deepCases = listOf(
            "autocoerct" to "autocorrect",
            "inacurte" to "inaccurate",
            "frustrtng" to "frustrating",
            "embarasing" to "embarrassing",
            "disaponting" to "disappointing",
            "imediatly" to "immediately",
            "unfortuntly" to "unfortunately",
            "acidentaly" to "accidentally",
            "specifcaly" to "specifically",
            "specifcly" to "specifically",
            "unbelivble" to "unbelievable",
            "restaraunt" to "restaurant",
            "maintainance" to "maintenance",
            "seperatly" to "separately",
            "seriusly" to "seriously",
            "especaly" to "especially",
        )
        val misses = mutableListOf<String>()
        for ((typed, expected) in deepCases) {
            val got = engine.suggest(typed, previousWord = null, autoCorrectEnabled = true).autoCorrectWord
            if (got != expected) {
                misses.add("$typed -> got=$got expected=$expected")
            }
        }
        assertTrue("Missed 2-edit deep typos:\n${misses.joinToString("\n")}", misses.isEmpty())
    }

    @Test
    fun auditsEverydaySingleFatFingerTypos() {
        val engine = loadEngine()
        val cases = listOf(
            "thw" to "the", "rhe" to "the", "yhe" to "the", "tje" to "the", "ghe" to "the",
            "ans" to "and", "abd" to "and", "snd" to "and", "amd" to "and",
            "dor" to "for", "gor" to "for", "fot" to "for", "fkr" to "for", "fpe" to "for",
            "yiu" to "you", "ypu" to "you", "tou" to "you", "hou" to "you", "yoy" to "you",
            "witg" to "with", "woth" to "with", "wirh" to "with", "wiyh" to "with",
            "hace" to "have", "hsve" to "have", "bave" to "have", "gsve" to "have",
            "thst" to "that", "thay" to "that", "rhat" to "that", "yhat" to "that",
            "thid" to "this", "rhis" to "this", "yhis" to "this", "tjis" to "this",
            "frik" to "from", "frok" to "from", "fron" to "from", "drom" to "from", "grom" to "from",
            "nkt" to "not", "noy" to "not", "vut" to "but", "byt" to "but",
            "jusr" to "just", "jist" to "just", "jyst" to "just", "hust" to "just", "kist" to "just",
            "likw" to "like", "likr" to "like", "lije" to "like", "loke" to "like",
            "knos" to "know", "knoe" to "know", "jnow" to "know", "lnow" to "know",
            "cqn" to "can", "csn" to "can", "wanr" to "want", "wsnt" to "want", "wqnt" to "want",
            "goinf" to "going", "goinh" to "going", "giing" to "going", "gping" to "going", "hoing" to "going",
            "realky" to "really", "reakly" to "really", "rwally" to "really", "teally" to "really",
            "sone" to "some", "spme" to "some", "sime" to "some", "aome" to "some",
            "timw" to "time", "timr" to "time", "tome" to "time", "yime" to "time",
            "goid" to "good", "gpod" to "good", "goos" to "good", "goof" to "good",
            "wirk" to "work", "wprk" to "work", "worj" to "work", "worl" to "work", "eork" to "work",
            "mske" to "make", "mqke" to "make", "maje" to "make", "makw" to "make", "makr" to "make",
            "whar" to "what", "whst" to "what", "whay" to "what", "wjat" to "what", "ehat" to "what",
            "abour" to "about", "aboyt" to "about", "abput" to "about", "abiut" to "about",
        )
        val misses = mutableListOf<String>()
        for ((typed, expected) in cases) {
            val got = engine.suggest(typed, previousWord = null, autoCorrectEnabled = true).autoCorrectWord
            if (got != expected) {
                misses.add("$typed -> got=$got expected=$expected")
            }
        }
        val report = File("build/reports/fat-finger-audit.txt")
        report.parentFile?.mkdirs()
        report.writeText("Passed ${cases.size - misses.size}/${cases.size}\nMisses:\n${misses.joinToString("\n")}\n")
        assertTrue("Too many fat-finger misses (${misses.size}/${cases.size}):\n${misses.joinToString("\n")}", misses.size <= 15)
    }

    @Test
    fun deadCenterTapsOnValidEverydayWordsAreNeverAutoTruncated() {
        val engine = loadEngine()
        val centers = buildMap<Char, Pair<Float, Float>> {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val offsets = listOf(0f, 0.45f, 1.35f)
            rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, ch ->
                    put(ch, ((c + offsets[r] + 0.5f) / 10f) to ((r + 0.5f) / 4f))
                }
            }
        }
        val geom = com.cornerstone.keyboard.predict.KeyGeometry(centers, keyWidthNorm = 0.10f, keyHeightNorm = 0.25f)
        val validWords = listOf(
            "folder", "peach", "router", "shaving", "stormy", "listens",
            "creamy", "taps", "pics", "codex", "swiped", "phoned", "nap", "dune", "dart",
        )
        for (word in validWords) {
            val taps = word.map { ch ->
                val (x, y) = centers.getValue(ch)
                com.cornerstone.keyboard.predict.TapPoint(x, y)
            }
            val got = engine.suggest(
                composingWord = word,
                previousWord = null,
                autoCorrectEnabled = true,
                tapPoints = taps,
                keyGeometry = geom,
            ).autoCorrectWord
            assertNull("Dead-center valid word '$word' must not be autocorrected (got $got)", got)
        }
    }

    @Test
    fun confirmedUserWordsPersistAcrossRestartsAndStopAutocorrecting() {
        val engine = loadEngine()
        engine.confirmUserWord("gboard")
        engine.confirmUserWord("thock")
        val saved = engine.serializeLearned()

        val fresh = loadEngine()
        fresh.restoreLearned(saved)
        assertNull(fresh.suggest("gboard", previousWord = null, autoCorrectEnabled = true).autoCorrectWord)
        assertNull(fresh.suggest("thock", previousWord = null, autoCorrectEnabled = true).autoCorrectWord)
    }
}
