set shell := ["bash", "-euo", "pipefail", "-c"]

default:
    @just --list

build: build-android build-linux

build-android:
    cd android && ./gradlew assembleDebug

build-linux:
    cd linux && cargo build

test: test-android test-linux

test-android:
    cd android && ./gradlew testDebugUnitTest

test-linux:
    cd linux && cargo test

lint:
    cd android && ./gradlew lintDebug ktlintCheck
    cd linux && cargo clippy --all-targets -- -D warnings

format:
    cd android && ./gradlew ktlintFormat
    cd linux && cargo fmt --all

check:
    cd android && ./gradlew lintDebug ktlintCheck testDebugUnitTest
    cd linux && cargo fmt --all -- --check && cargo clippy --all-targets -- -D warnings && cargo test

clean:
    cd android && ./gradlew clean
    cd linux && cargo clean
