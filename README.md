# Komik — native browser & gallery (repurpose dari VB-7/Tools_Chatbot)

Rough parity dengan Komik.aia (MIT):
- Browser WebView single-tab + multi-id internal, start https://nhentai.net/
- Gallery folder /Download/N_Comic/ (ListView) + .nomedia
- AdBlock v1 minimal: host + ABP rules + whitelist + cosmetic inject
- Download via DownloadManager ke N_Comic
- Toggle Browser/Gallery via 1 tombol, Back = goBack / kembali ke browser

Build: GitHub Actions (.github/workflows/build.yml) -> APK debug.
