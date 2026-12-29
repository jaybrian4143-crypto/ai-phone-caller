@echo off
rem Runs cargo with the toolchain on drive D:, for example: build.cmd test
rem "build.cmd android" builds the library for the phone.
setlocal
cd /d "%~dp0"
set "RUSTUP_HOME=D:\Rust\rustup"
set "CARGO_HOME=D:\Rust\cargo"
set "PATH=%CARGO_HOME%\bin;%PATH%"
if not "%~1"=="android" (
    cargo %*
    exit /b
)
set "NDK=D:\Android\Sdk\ndk\30.0.16248370\toolchains\llvm\prebuilt\windows-x86_64\bin"
rem 33 is the minSdk of the app.
set "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=%NDK%\aarch64-linux-android33-clang.cmd"
set "CC_aarch64_linux_android=%NDK%\aarch64-linux-android33-clang.cmd"
set "AR_aarch64_linux_android=%NDK%\llvm-ar.exe"
cargo build --release --lib --locked --target aarch64-linux-android
