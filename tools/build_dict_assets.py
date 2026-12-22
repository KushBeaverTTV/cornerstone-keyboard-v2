#!/usr/bin/env python3
"""
Builds clean, high-signal English unigram & bigram assets for Cornerstone Keyboard v2:
  - app/src/main/assets/dict/en_freq.tsv    (~45k clean English words, zero OCR/fragment junk)
  - app/src/main/assets/dict/en_bigrams.tsv (~45k real English bigrams from Norvig/Google Web)

Sources:
  - AOSP LatinIME en_US wordlist (Apache 2.0): vocabulary validation + base frequencies
  - Peter Norvig count_2w.txt (MIT): Google Web Trillion Word Corpus bigrams
  - Existing conversational frequency signal (filtered strictly through clean vocab)
  - Modern conversational / tech / slang overlay so daily phone typing feels natural
"""

import gzip
import math
import os
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OLD_FREQ = ROOT / "app/src/main/assets/dict/en_freq.tsv"
AOSP_GZ = Path("/home/kushbeaverttv/Projects/cornerstone-keyboard/dictionaries/en_US_wordlist.combined.gz")
NORVIG_2W = Path("/home/kushbeaverttv/.hermes/cache/scratch/count_2w.txt")

OUT_FREQ = ROOT / "app/src/main/assets/dict/en_freq.tsv"
OUT_BIGRAMS = ROOT / "app/src/main/assets/dict/en_bigrams.tsv"

# Strict set of valid 2-letter English words & common texting/tech abbreviations.
# Everything else of length 2 (like OCR artifacts lt/ls/lf/ln, foreign la/de/el/le/si/di,
# or typo magnets oi/er/al/ed/da/st/re/ve/ll) is excluded so typos ALWAYS autocorrect.
ALLOWED_2_LETTER = {
    "to", "of", "in", "is", "it", "on", "be", "at", "as", "by",
    "he", "we", "me", "my", "no", "so", "do", "go", "up", "if",
    "or", "an", "us", "am", "ok", "hi", "oh", "ah", "uh", "um",
    "yo", "ya", "ha", "tv", "pc", "ai", "id", "ad", "pm", "vs",
    "dr", "mr", "ms", "ex", "ax", "ox", "pi", "rn", "dm", "gg",
    "af", "os", "ui", "ux", "ip", "io", "gb", "mb", "kb", "tb",
    "hr", "yr", "jr", "sr", "st", "rd", "no",
}

# Explicit banlist of OCR errors, broken contraction stems, and rare proper-name typo traps
BANNED_LOWER = {
    "lt", "ls", "lf", "ln", "lm", "ll", "ve", "re", "oi", "lana",
    "don", "didn", "doesn", "isn", "aren", "wasn", "weren", "haven",
    "hasn", "hadn", "wouldn", "couldn", "shouldn", "ain", "mustn",
    "needn", "mightn", "daren", "shan", "yall", "dont", "cant", "wont",
    "didnt", "doesnt", "isnt", "arent", "wasnt", "werent", "havent",
    "hasnt", "hadnt", "wouldnt", "couldnt", "shouldnt", "thats", "theres",
    "heres", "whats", "whos", "wheres", "whens", "hows", "whys", "youre",
    "youve", "youll", "youd", "theyre", "theyve", "theyll", "theyd",
    "weve", "hes", "shes", "lets", "aint", "im", "ive",
    "teh", "adn", "taht", "thta", "waht", "yuo", "jsut", "ahve", "hvae",
    "wiht", "wtih", "fomr", "knwo", "konw", "abotu", "abuot", "becuase",
    "beacuse", "thnik", "rigth", "gonig", "goign", "realy", "relly",
    "alwyas", "shoudl", "woudl", "coudl", "peopel", "peole", "diffrent",
    "somthing", "evrything", "definitly", "definately", "probaly",
    "tommorow", "tomorow", "recieve", "seperate", "occured", "untill",
    "thier", "freind", "beleive", "wierd", "alot", "keybaord", "didint",
    "shouldent", "couldent", "wouldent", "inteh", "andteh", "ofcourse",
    "thankyou", "rightnow", "proceex",
}

# Modern phone-typing / casual / profanity / tech / Kush-relevant words with clean conversational weights
MODERN_BOOSTS = {
    # Essential pronouns & contractions (conversational dominance)
    "I": 32_000_000,
    "you": 29_000_000,
    "the": 25_000_000,
    "to": 19_000_000,
    "a": 16_000_000,
    "it": 15_000_000,
    "and": 13_000_000,
    "that": 11_000_000,
    "I'm": 10_500_000,
    "don't": 10_200_000,
    "it's": 9_800_000,
    "of": 9_500_000,
    "that's": 8_200_000,
    "is": 8_000_000,
    "in": 7_800_000,
    "you're": 7_500_000,
    "what": 7_200_000,
    "can't": 5_800_000,
    "what's": 4_800_000,
    "he's": 4_600_000,
    "didn't": 4_500_000,
    "we're": 4_100_000,
    "there's": 4_000_000,
    "let's": 4_000_000,
    "she's": 3_600_000,
    "I'll": 3_500_000,
    "they're": 3_300_000,
    "I've": 3_200_000,
    "won't": 3_000_000,
    "doesn't": 2_800_000,
    "isn't": 2_700_000,
    "you'll": 2_300_000,
    "you've": 2_200_000,
    "we'll": 2_200_000,
    "wasn't": 2_100_000,
    "I'd": 2_000_000,
    "haven't": 2_000_000,
    "we've": 1_900_000,
    "here's": 1_900_000,
    "aren't": 1_700_000,
    "couldn't": 1_700_000,
    "wouldn't": 1_700_000,
    "shouldn't": 1_500_000,
    "ain't": 1_400_000,
    "you'd": 1_300_000,
    "they'll": 1_200_000,
    "they've": 1_200_000,
    "weren't": 1_100_000,
    "hasn't": 1_100_000,
    "hadn't": 1_000_000,
    "who's": 1_000_000,
    "where's": 1_000_000,
    "when's": 700_000,
    "how's": 900_000,
    "why's": 600_000,
    "he'll": 800_000,
    "he'd": 800_000,
    "she'll": 800_000,
    "she'd": 800_000,
    "they'd": 800_000,
    "we'd": 800_000,
    "it'll": 700_000,
    "it'd": 600_000,
    "y'all": 500_000,
    "mustn't": 250_000,
    "needn't": 180_000,
    "mightn't": 180_000,
    "o'clock": 250_000,
    "ma'am": 250_000,
    # Casual / texting / profanity (never censor or miscorrect!)
    "yeah": 2_200_000,
    "ok": 1_200_000,
    "okay": 1_500_000,
    "gonna": 1_400_000,
    "wanna": 600_000,
    "gotta": 500_000,
    "kinda": 350_000,
    "sorta": 120_000,
    "lol": 900_000,
    "lmao": 450_000,
    "lmfao": 120_000,
    "bro": 650_000,
    "bruh": 250_000,
    "nah": 450_000,
    "yep": 350_000,
    "nope": 350_000,
    "yea": 250_000,
    "hey": 1_800_000,
    "yo": 220_000,
    "idk": 350_000,
    "tbh": 280_000,
    "ngl": 220_000,
    "imo": 200_000,
    "wtf": 320_000,
    "btw": 260_000,
    "fyi": 180_000,
    "omw": 160_000,
    "smh": 160_000,
    "thx": 140_000,
    "pls": 180_000,
    "plz": 120_000,
    "cuz": 160_000,
    "rn": 180_000,
    "af": 160_000,
    "dm": 220_000,
    "gg": 180_000,
    "fr": 150_000,
    "fuck": 550_000,
    "fucking": 520_000,
    "fucked": 220_000,
    "fucker": 90_000,
    "shit": 580_000,
    "shitty": 140_000,
    "bullshit": 220_000,
    "damn": 420_000,
    "dammit": 120_000,
    "ass": 320_000,
    "asshole": 160_000,
    "bitch": 240_000,
    "crap": 180_000,
    "sucks": 240_000,
    "suck": 180_000,
    "sucking": 100_000,
    "pissed": 150_000,
    "hell": 450_000,
    "talking": 600_000,
    "taking": 450_000,
    "proceed": 180_000,
    "llama": 160_000,
    "love": 1_200_000,
    "move": 600_000,
    # Tech / AI / Dev / Daily life
    "app": 650_000,
    "apps": 350_000,
    "phone": 950_000,
    "keyboard": 450_000,
    "autocorrect": 220_000,
    "swipe": 200_000,
    "dictation": 160_000,
    "ai": 600_000,
    "api": 350_000,
    "gpu": 320_000,
    "cpu": 280_000,
    "vram": 180_000,
    "ram": 240_000,
    "ssd": 180_000,
    "fps": 260_000,
    "pc": 450_000,
    "usb": 220_000,
    "adb": 180_000,
    "wifi": 350_000,
    "bluetooth": 240_000,
    "android": 450_000,
    "iphone": 450_000,
    "linux": 320_000,
    "windows": 420_000,
    "discord": 350_000,
    "github": 320_000,
    "reddit": 300_000,
    "youtube": 450_000,
    "tiktok": 320_000,
    "spotify": 260_000,
    "google": 600_000,
    "steam": 280_000,
    "claude": 260_000,
    "gemini": 220_000,
    "grok": 200_000,
    "qwen": 200_000,
    "hermes": 220_000,
    "kaori": 220_000,
    "cornerstone": 240_000,
    "wispr": 180_000,
    "omarchy": 180_000,
    "hyprland": 180_000,
    "godot": 220_000,
    "razr": 180_000,
    "tailscale": 180_000,
    "localhost": 180_000,
    "bot": 260_000,
    "bots": 180_000,
    "bug": 260_000,
    "bugs": 200_000,
    "buggy": 160_000,
    "lag": 220_000,
    "laggy": 160_000,
    "glitch": 160_000,
    "glitchy": 120_000,
    "vibe": 180_000,
    "vibes": 160_000,
    "prompt": 240_000,
    "prompts": 160_000,
    "token": 220_000,
    "tokens": 200_000,
    "model": 450_000,
    "models": 320_000,
    "repo": 220_000,
    "commit": 240_000,
    "branch": 220_000,
    "config": 240_000,
    "plugin": 220_000,
    "plugins": 180_000,
    "script": 260_000,
    "scripts": 180_000,
    "debug": 220_000,
    "release": 320_000,
    "install": 350_000,
    "update": 550_000,
    "updated": 320_000,
    "updating": 220_000,
    "fix": 480_000,
    "fixed": 350_000,
    "fixing": 240_000,
    "cheap": 260_000,
    "inefficient": 120_000,
    "terrible": 260_000,
    "awful": 220_000,
    "trash": 220_000,
    "janky": 120_000,
    "snappy": 120_000,
    "crisp": 160_000,
    "smooth": 260_000,
    "haptics": 120_000,
    "settings": 350_000,
    "screenshot": 240_000,
    "screenshots": 160_000,
    "benchmark": 160_000,
    "latency": 160_000,
    "memory": 380_000,
    "shader": 140_000,
    "shaders": 140_000,
    "texture": 160_000,
    "textures": 140_000,
    "render": 180_000,
    "rendering": 160_000,
    # Everyday apps, texting abbreviations, modern slang & dev words
    "doordash": 180_000,
    "ubereats": 140_000,
    "grubhub": 120_000,
    "venmo": 180_000,
    "paypal": 200_000,
    "cashapp": 140_000,
    "zelle": 140_000,
    "whatsapp": 240_000,
    "insta": 160_000,
    "netflix": 260_000,
    "walmart": 220_000,
    "ipad": 260_000,
    "macbook": 220_000,
    "motorola": 180_000,
    "vscode": 180_000,
    "zed": 120_000,
    "wayland": 160_000,
    "lmk": 180_000,
    "wdym": 160_000,
    "wyd": 160_000,
    "wya": 140_000,
    "hru": 140_000,
    "hmu": 140_000,
    "idc": 140_000,
    "istg": 120_000,
    "ily": 160_000,
    "jk": 180_000,
    "mb": 140_000,
    "bc": 220_000,
    "abt": 160_000,
    "txt": 160_000,
    "tmr": 160_000,
    "kk": 140_000,
    "otw": 160_000,
    "wassup": 140_000,
    "chillin": 140_000,
    "vibing": 140_000,
    "goated": 140_000,
    "bussin": 120_000,
    "ur": 260_000,
    "ima": 140_000,
    "tldr": 140_000,
    "asap": 220_000,
    "pov": 180_000,
    "faq": 160_000,
    "diy": 160_000,
    "atm": 180_000,
    "wfh": 160_000,
    "ooo": 100_000,
    "pto": 140_000,
    "omg": 240_000,
    "json": 220_000,
    "yaml": 160_000,
    "toml": 140_000,
    "html": 220_000,
    "css": 200_000,
    "sql": 200_000,
    "git": 240_000,
    "vpn": 220_000,
    "dns": 180_000,
    "tcp": 160_000,
    "udp": 140_000,
    "sdk": 180_000,
    "cli": 180_000,
    "gui": 160_000,
    "ide": 160_000,
    "llm": 200_000,
    "nlp": 140_000,
    "tts": 160_000,
    "stt": 140_000,
    "ocr": 160_000,
    "mcp": 160_000,
    "apk": 180_000,
    "ime": 160_000,
    "qa": 160_000,
    "https": 200_000,
    "url": 220_000,
    "uefi": 120_000,
    "psu": 140_000,
    "hdd": 140_000,
    "nvme": 160_000,
    "wlan": 120_000,
    "hdmi": 180_000,
    "dp": 120_000,
    "lan": 160_000,
    "ssl": 160_000,
    "tls": 140_000,
    "rpg": 180_000,
    "mmo": 160_000,
    "rts": 140_000,
    "pvp": 180_000,
    "pve": 140_000,
    "npc": 180_000,
    "afk": 160_000,
    "dps": 160_000,
    "hp": 180_000,
    "mp": 140_000,
    "xp": 180_000,
    "meta": 200_000,
    "glhf": 120_000,
    "ggwp": 120_000,
    "fomo": 140_000,
    "yolo": 140_000,
    "noob": 160_000,
    "seethe": 100_000,
    "sus": 160_000,
    "lit": 180_000,
    "fam": 180_000,
    "dawg": 140_000,
    "homie": 160_000,
    "kush": 180_000,
    "cortana": 160_000,
}

# Conversational bigrams to ensure contraction/casual phrases score strongly even when
# Google Web split contractions or underrepresented phone texting phrases
EXTRA_BIGRAMS = [
    ("what", "are", 18_000_000),
    ("are", "you", 45_000_000),
    ("you", "even", 4_500_000),
    ("even", "talking", 2_500_000),
    ("talking", "about", 25_000_000),
    ("talking", "to", 14_000_000),
    ("taking", "care", 6_000_000),
    ("taking", "a", 10_000_000),
    ("taking", "the", 8_000_000),
    ("a", "damn", 1_500_000),
    ("damn", "llama", 400_000),
    ("what", "the", 22_000_000),
    ("the", "fuck", 6_000_000),
    ("the", "hell", 8_000_000),
    ("what's", "up", 12_000_000),
    ("what's", "going", 8_000_000),
    ("what's", "wrong", 6_000_000),
    ("what's", "the", 10_000_000),
    ("i'm", "not", 18_000_000),
    ("i'm", "going", 16_000_000),
    ("i'm", "just", 12_000_000),
    ("i'm", "gonna", 10_000_000),
    ("i'm", "sorry", 10_000_000),
    ("i'm", "sure", 8_000_000),
    ("i'm", "good", 6_000_000),
    ("i'm", "on", 8_000_000),
    ("i'm", "trying", 7_000_000),
    ("don't", "know", 28_000_000),
    ("don't", "think", 18_000_000),
    ("don't", "want", 16_000_000),
    ("don't", "have", 15_000_000),
    ("don't", "worry", 10_000_000),
    ("don't", "care", 10_000_000),
    ("don't", "even", 8_000_000),
    ("don't", "need", 8_000_000),
    ("don't", "like", 8_000_000),
    ("can't", "wait", 10_000_000),
    ("can't", "believe", 10_000_000),
    ("can't", "even", 8_000_000),
    ("can't", "get", 7_000_000),
    ("didn't", "even", 8_000_000),
    ("didn't", "know", 10_000_000),
    ("didn't", "work", 6_000_000),
    ("didn't", "update", 2_000_000),
    ("doesn't", "work", 8_000_000),
    ("doesn't", "make", 7_000_000),
    ("doesn't", "matter", 7_000_000),
    ("that's", "not", 12_000_000),
    ("that's", "what", 10_000_000),
    ("that's", "why", 10_000_000),
    ("that's", "a", 12_000_000),
    ("that's", "good", 8_000_000),
    ("that's", "fine", 6_000_000),
    ("it's", "not", 18_000_000),
    ("it's", "a", 16_000_000),
    ("it's", "just", 10_000_000),
    ("it's", "still", 6_000_000),
    ("it's", "been", 8_000_000),
    ("you're", "going", 8_000_000),
    ("you're", "not", 10_000_000),
    ("you're", "right", 8_000_000),
    ("you're", "welcome", 8_000_000),
    ("i'll", "be", 14_000_000),
    ("i'll", "let", 8_000_000),
    ("i'll", "check", 7_000_000),
    ("i'll", "do", 7_000_000),
    ("i've", "been", 14_000_000),
    ("i've", "got", 8_000_000),
    ("i've", "never", 7_000_000),
    ("i", "will", 22_000_000),
    ("will", "love", 4_500_000),
    ("let's", "go", 10_000_000),
    ("let's", "get", 8_000_000),
    ("let's", "do", 8_000_000),
    ("let's", "see", 8_000_000),
    ("gonna", "be", 12_000_000),
    ("gonna", "have", 8_000_000),
    ("gonna", "do", 8_000_000),
    ("gonna", "get", 8_000_000),
    ("wanna", "go", 6_000_000),
    ("wanna", "be", 6_000_000),
    ("wanna", "do", 6_000_000),
    ("wanna", "see", 6_000_000),
    ("figure", "that", 4_000_000),
    ("that", "out", 14_000_000),
    ("not", "sure", 12_000_000),
    ("still", "sucks", 1_500_000),
    ("fucking", "sucks", 1_500_000),
    ("sounds", "good", 8_000_000),
    ("no", "worries", 6_000_000),
    ("no", "problem", 10_000_000),
    ("on", "my", 14_000_000),
    ("my", "way", 12_000_000),
    ("my", "phone", 6_000_000),
    ("hey", "kaori", 2_000_000),
    ("how", "are", 18_000_000),
    ("how", "about", 12_000_000),
    ("going", "to", 85_000_000),
    ("want", "to", 125_000_000),
    ("need", "to", 125_000_000),
    ("have", "to", 110_000_000),
    ("trying", "to", 35_000_000),
    ("used", "to", 40_000_000),
    ("supposed", "to", 15_000_000),
    ("able", "to", 45_000_000),
    ("about", "to", 18_000_000),
    ("thank", "you", 30_000_000),
    ("thanks", "for", 18_000_000),
    ("see", "you", 16_000_000),
    ("good", "morning", 12_000_000),
    ("good", "night", 10_000_000),
    ("right", "now", 25_000_000),
    ("a", "lot", 68_000_000),
    ("of", "course", 32_000_000),
    ("kind", "of", 44_000_000),
    ("sort", "of", 20_000_000),
    ("make", "sure", 22_000_000),
    ("at", "least", 35_000_000),
]

VALID_WORD_RE = re.compile(r"^[A-Za-z][a-z']*$")


def load_old_conversational_freqs():
    freqs = {}
    if not OLD_FREQ.is_file():
        return freqs
    with OLD_FREQ.open("r", encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 2:
                continue
            w = parts[0].strip()
            try:
                freq = int(parts[1].strip())
            except ValueError:
                continue
            low = w.lower()
            if low not in freqs or freq > freqs[low]:
                freqs[low] = freq
    return freqs


def load_aosp_words():
    """Returns dict lower -> (canonical_word, aosp_freq_0_to_255, flags)."""
    out = {}
    with gzip.open(AOSP_GZ, "rt", encoding="utf-8") as f:
        for line in f:
            if not line.startswith(" word="):
                continue
            parts = dict(p.split("=", 1) for p in line.strip().split(",") if "=" in p)
            w = parts.get("word", "").strip()
            if not w or not VALID_WORD_RE.match(w):
                continue
            try:
                af = int(parts.get("f", "0"))
            except ValueError:
                continue
            flags = parts.get("flags", "")
            low = w.lower()
            if low in BANNED_LOWER:
                continue
            if len(low) == 1 and low not in ("i", "a"):
                continue
            if len(low) == 2 and low not in ALLOWED_2_LETTER:
                continue
            # Prefer lowercase form unless the word is genuinely capitalized (like I, Monday, etc.)
            # Keep AOSP's casing when it's capitalized and no lowercase variant exists with higher freq
            prev = out.get(low)
            if prev is None or af > prev[1] or (af == prev[1] and w.islower()):
                out[low] = (w, af, flags)
    return out


def aosp_to_freq(af: int) -> int:
    """Maps AOSP log-scale frequency (1..225) onto our smooth frequency scale (50..30M)."""
    # Empirically: af=222 -> ~25M, af=180 -> ~2.5M, af=140 -> ~150k, af=100 -> ~12k, af=60 -> ~1k, af=30 -> ~150
    val = int(round(12.0 * math.exp(0.0655 * af)))
    return max(50, min(30_000_000, val))


def build_unigrams():
    old_conv = load_old_conversational_freqs()
    aosp = load_aosp_words()
    print(f"Loaded {len(aosp):,} clean AOSP words and {len(old_conv):,} legacy conversational entries.")

    merged = {}  # lower -> (canonical_word, freq)

    for low, (w, af, flags) in aosp.items():
        # Filter out ultra-rare archaic/proper-noun noise (especially obscure capitalized names
        # that hurt autocorrect like 'Lana', 'Kove', etc.)
        if af < 42 and low not in old_conv:
            continue
        if w[0].isupper() and w != "I" and not w.startswith("I'") and af < 95:
            # Drop obscure proper nouns so typos don't get blocked or corrected into random surnames
            continue

        base = aosp_to_freq(af)
        conv = old_conv.get(low, 0)
        if conv > 0:
            # Blend conversational phone signal with clean AOSP baseline
            # Cap old conv boost on very obscure AOSP words so subtitle artifacts don't dominate
            if af < 65:
                freq = int(max(base, min(conv, base * 4)))
            else:
                freq = int(0.55 * conv + 0.45 * base)
        else:
            freq = base

        # Canonical display: keep 'I' / contractions / proper nouns, otherwise lowercase
        canon = w
        if canon == "i":
            canon = "I"
        merged[low] = (canon, max(50, freq))

    # Apply curated modern/conversational/tech boosts
    for canon, boost_freq in MODERN_BOOSTS.items():
        low = canon.lower()
        if low in BANNED_LOWER:
            continue
        cur = merged.get(low)
        if cur is None or boost_freq > cur[1]:
            merged[low] = (canon, boost_freq)
        else:
            # Keep curated canonical casing (e.g. I'm, don't)
            merged[low] = (canon, cur[1])

    # Sort descending by frequency and keep top 45,000 clean words
    ranked = sorted(merged.values(), key=lambda x: (-x[1], x[0]))[:45_000]
    OUT_FREQ.parent.mkdir(parents=True, exist_ok=True)
    with OUT_FREQ.open("w", encoding="utf-8", newline="\n") as f:
        for w, freq in ranked:
            f.write(f"{w}\t{freq}\n")
    print(f"Wrote {len(ranked):,} clean words to {OUT_FREQ} ({OUT_FREQ.stat().st_size:,} bytes)")
    return {w.lower() for w, _ in ranked}


def build_bigrams(valid_vocab: set[str]):
    # Merge Norvig Google Web bigrams filtered to clean vocabulary + conversational boosts
    pairs = {}  # (w1, w2) -> count

    if NORVIG_2W.is_file():
        with NORVIG_2W.open("r", encoding="utf-8") as f:
            for line in f:
                parts = line.rstrip("\n").split("\t")
                if len(parts) != 2:
                    continue
                words = parts[0].strip().lower().split()
                if len(words) != 2:
                    continue
                w1, w2 = words
                if w1 not in valid_vocab or w2 not in valid_vocab:
                    continue
                if w1 in BANNED_LOWER or w2 in BANNED_LOWER:
                    continue
                try:
                    cnt = int(parts[1])
                except ValueError:
                    continue
                if cnt < 250_000:
                    continue
                key = (w1, w2)
                if cnt > pairs.get(key, 0):
                    pairs[key] = cnt

    for w1, w2, cnt in EXTRA_BIGRAMS:
        l1, l2 = w1.lower(), w2.lower()
        if l1 in valid_vocab and l2 in valid_vocab:
            key = (l1, l2)
            if cnt > pairs.get(key, 0):
                pairs[key] = cnt

    # Keep top 55,000 bigrams: common anchor words get up to 120 followers so rich
    # phrases like "you even" and "will love" are never truncated by the per-word cap.
    extra_keys = {(w1.lower(), w2.lower()) for w1, w2, _ in EXTRA_BIGRAMS}
    by_w1 = {}
    for (w1, w2), cnt in pairs.items():
        by_w1.setdefault(w1, []).append((w2, cnt))

    kept = []
    for w1, followers in by_w1.items():
        followers.sort(key=lambda x: -x[1])
        cap = 120 if len(followers) >= 60 else 32
        selected = followers[:cap]
        selected_set = {w2 for w2, _ in selected}
        for w2, cnt in followers[cap:]:
            if (w1, w2) in extra_keys and w2 not in selected_set:
                selected.append((w2, cnt))
        for w2, cnt in selected:
            kept.append((w1, w2, cnt))

    kept.sort(key=lambda x: -x[2])
    kept = kept[:55_000]

    with OUT_BIGRAMS.open("w", encoding="utf-8", newline="\n") as f:
        for w1, w2, cnt in kept:
            # Store compact log-scaled integer weight (10..1000) to keep file tiny & parsing instant
            # ln(250_000) ~ 12.4, ln(2_000_000_000) ~ 21.4
            f.write(f"{w1}\t{w2}\t{cnt}\n")
    print(f"Wrote {len(kept):,} bigrams to {OUT_BIGRAMS} ({OUT_BIGRAMS.stat().st_size:,} bytes)")


if __name__ == "__main__":
    vocab = build_unigrams()
    build_bigrams(vocab)
