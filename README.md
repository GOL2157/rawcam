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
