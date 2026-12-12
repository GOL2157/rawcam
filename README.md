# RawCam
RAW-only (DNG) camera for Android 10+ with fully manual shutter, ISO and focus. Photos go to DCIM/RawCam.

## Build the APK on GitHub, from Termux
    termux-setup-storage
    pkg install git gh unzip
    unzip ~/storage/downloads/RawCam.zip -d ~/rawcam
    cd ~/rawcam
    gh auth login
    git config --global user.name "Your Name"
    git config --global user.email "you@example.com"
    git init -b main
    git add .
    git commit -m "RawCam"
    gh repo create rawcam --private --source=. --push
    gh run watch
    gh run download -n rawcam-apk -D ~/storage/downloads

If `gh auth login` lacks permission to push the workflow file, run `gh auth refresh -s workflow`.
Then open app-debug.apk from Downloads and allow installing from that source.

Or open this folder in Android Studio and choose Build > Build APK.

Each GitHub build is signed with a new debug key: uninstall the old app before installing a newer build.

## Memory buffer
Each DNG is held in RAM before anything is written, and PNGs are developed from there. The slider at the bottom of
Settings (256 to 4096 MB, default 1024) limits how much may wait. Keep the app open until the PNGs are saved.

## Gallery
Swipe right on the viewfinder to see every image in DCIM/RawCam (subfolders such as _Trash are not shown).
Allow photo access when asked, so photos from earlier installs appear too.

## Processed PNG
Each photo can also be developed on the phone with LibRaw (same settings as
`dcraw_emu -4 -W +M -j -c 0 -w -q 11 -o 1`, then sRGB encoding, 16-bit PNG).
LibRaw (LGPL 2.1 / CDDL) is downloaded at build time into app/src/main/cpp/LibRaw.
For a local build run: git clone --depth 1 --branch 0.21.3 https://github.com/LibRaw/LibRaw app/src/main/cpp/LibRaw

## Hidden terminal
Tap the storage/battery text at the top five times. Type `help`. `dcraw -4 -W +M -j -c 0 -w -q 11 -o 1 *.dng`
develops every DNG in DCIM/RawCam. Other commands run in the Android shell inside the app sandbox.
