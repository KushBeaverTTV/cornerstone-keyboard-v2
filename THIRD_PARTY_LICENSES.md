# Third-Party Licenses

Cornerstone Keyboard v2 is a clean-room Kotlin + Jetpack Compose implementation.

## English Frequency Wordlist (`app/src/main/assets/dict/en_freq.tsv`)

Clean vocabulary validated against AOSP LatinIME `en_US_wordlist` (Apache License 2.0) and
blended with conversational word frequencies from Hermit Dave's FrequencyWords (`en_50k.txt`, MIT License).

## English Bigram Table (`app/src/main/assets/dict/en_bigrams.tsv`)

Derived from Peter Norvig's Google Web Trillion Word Corpus n-grams (`count_2w.txt`),
licensed under the MIT License.

---

### MIT License (Hermit Dave FrequencyWords & Peter Norvig n-grams)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

### Apache License 2.0 (AOSP LatinIME Wordlist)

Licensed under the Apache License, Version 2.0 (the "License"); you may not use
the wordlist files except in compliance with the License. You may obtain a copy
of the License at http://www.apache.org/licenses/LICENSE-2.0.

---

## Neural Swipe Models (`app/src/main/assets/swipe/`)

Powered by **FUTO Swipe** (`honorable_sturgeon`, `magic_macaw`, and `chosen_planarian` model weights
from `futo-org/futo-swipe`), licensed under the **FUTO Model Weights License 1.0**
(full text bundled in `app/src/main/assets/swipe/FUTO_MODEL_LICENSE.md`).
All inference, preprocessing, trie beam search, and scoring code in Cornerstone Keyboard is
written clean-room in Kotlin and runs on **ExecuTorch Android** (`org.pytorch:executorch-android`,
BSD 3-Clause License).
