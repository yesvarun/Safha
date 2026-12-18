# Patrika for Android

The app is the same Patrika web app (`../index.html`) packed inside an Android wrapper.
GitHub builds it automatically whenever `index.html` or anything in `android/` changes.

**Download:** https://github.com/yesvarun/Safha/releases/latest/download/Patrika.apk

What the wrapper adds:
- Opens offline: the app and the PDF engine (pdf.js) are inside the APK. Gemini (AI reflow) and web fonts still need internet.
- "Open with Patrika" and "Share → Patrika" for PDF files.
- Keeps converting with the screen off (a "Converting…" notification shows while it works).
- Read-aloud through the phone's own text-to-speech voices.
- Kosh dictionary: long-press a word in an article → **Kosh** for the full meaning, Hindi/Punjabi hint and synonyms.
  Looked-up words are kept with their sentence and get a dotted underline; **Open in Kosh** sends the word and sentence to the Kosh app.
  (In the web version at yesvarun.github.io/Safha the words go straight into Kosh's own list, since both share the same site.)
- Status bar follows the reading theme.

Every build is signed with `patrika.jks` (password `patrika-app`), so new versions install over old ones
and keep your library. For a Play Store release, move this key into a GitHub secret first.
