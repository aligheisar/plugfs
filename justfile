set shell := ["bash", "-euo", "pipefail", "-c"]

default:
    @just --list

build: build-android build-linux

build-android:
    cd android && ./gradlew assembleDebug

build-linux:
    cd linux && cargo build

build-simulator:
    cd linux && cargo build --features simulator --bin plugfs-sim

test: test-android test-linux

test-android:
    cd android && ./gradlew testDebugUnitTest

test-linux:
    cd linux && cargo test

test-simulator:
    cd linux && cargo test --features simulator --bin plugfs-sim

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
