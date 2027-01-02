# Experimental English captions OCR

The optional `en_PP-OCRv5_mobile_rec` recogniser is a second English OCR path, not a replacement for
ML Kit. It is downloaded only from **Settings › Models & downloads › English captions OCR
(experimental)** (about 8 MB), verified against pinned SHA-256 values, and then used for English
free-text regions (captions, titles and signs) and for enclosed regions whose ML Kit reading is weak.
Strong enclosed dialogue stays on ML Kit.

The recogniser reads one line at a time. Container crops are split into ink-row bands, each line keeps
its natural aspect at height 48 instead of being squeezed to a fixed 320 px width, and exceptionally
long lines are read in overlapping segments.

## Device check

1. Install the fixed-signed debug build over the existing Debug copy only after its certificate
   fingerprint has been verified.
2. On Wi-Fi, download **English captions OCR (experimental)** in Settings.
3. Retranslate the same reference page and check `STAMFORD, CONNECTICUT`,
   `BATTLECARRIER PERICLES`, the Bobbi Morse caption, `S.H.I.E.L.D.`, duplicates and blank captions.
4. If that page improves, check three more pages before treating the recogniser as the default.
5. Deleting the model in Settings returns English OCR to ML Kit alone.

Model source and licence: PaddlePaddle `en_PP-OCRv5_mobile_rec_onnx`, Apache-2.0; exact files,
revision and SHA-256 values are recorded in `NOTICE`.
