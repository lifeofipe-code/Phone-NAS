Windows SDK 10.0.26100 packaging tools (makeappx, makepri, signtool) used by "npm run dist:store".
Copied from electron-builder's win-codesign@1.1.0 bundle; its *.manifest files came with CRLF line endings,
which stops makeappx.exe from starting ("side-by-side configuration is incorrect"). These copies use LF.
