# SPDX-License-Identifier: Apache-2.0
#
# Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.

BUILDDIR ?= $(CURDIR)/build
DESTDIR ?= $(CURDIR)/out

NDK_GO_ARCH_MAP_x86 := 386
NDK_GO_ARCH_MAP_x86_64 := amd64
NDK_GO_ARCH_MAP_arm := arm
NDK_GO_ARCH_MAP_arm64 := arm64
NDK_GO_ARCH_MAP_mips := mipsx
NDK_GO_ARCH_MAP_mips64 := mips64x

comma := ,
CLANG_FLAGS := --target=$(TARGET) --sysroot=$(SYSROOT)
export CGO_CFLAGS := $(CLANG_FLAGS) $(subst -mthumb,-marm,$(CFLAGS))
export CGO_LDFLAGS := $(CLANG_FLAGS) $(patsubst -Wl$(comma)--build-id=%,-Wl$(comma)--build-id=none,$(LDFLAGS)) -Wl,-soname=libdrivetek-connect-go.so
export GOARCH := $(NDK_GO_ARCH_MAP_$(ANDROID_ARCH_NAME))
export GOOS := android
export CGO_ENABLED := 1

GO_VERSION := 1.24.3
GO_PLATFORM := $(shell uname -s | tr '[:upper:]' '[:lower:]')-$(NDK_GO_ARCH_MAP_$(shell uname -m))
GO_TARBALL := go$(GO_VERSION).$(GO_PLATFORM).tar.gz
GO_HASH_darwin-amd64 := 13e6fe3fcf65689d77d40e633de1e31c6febbdbcb846eb05fc2434ed2213e92b
GO_HASH_darwin-arm64 := 64a3fa22142f627e78fac3018ce3d4aeace68b743eff0afda8aae0411df5e4fb
GO_HASH_linux-amd64 := 3333f6ea53afa971e9078895eaa4ac7204a8c6b5c68c10e6bc9a33e8e391bdd8

default: $(DESTDIR)/libdrivetek-connect-go.so

$(GRADLE_USER_HOME)/caches/golang/$(GO_TARBALL):
	mkdir -p "$(dir $@)"
	flock "$@.lock" -c ' \
	[ -f "$@" ] && exit 0; \
	curl -o "$@.tmp" "https://dl.google.com/go/$(GO_TARBALL)" && \
	echo "$(GO_HASH_$(GO_PLATFORM))  $@.tmp" | sha256sum -c && \
	mv "$@.tmp" "$@"'

$(BUILDDIR)/go-$(GO_VERSION)/.prepared: $(GRADLE_USER_HOME)/caches/golang/$(GO_TARBALL)
	mkdir -p "$(dir $@)"
	flock "$@.lock" -c ' \
	[ -f "$@" ] && exit 0; \
	tar -C "$(dir $@)" --strip-components=1 -xzf "$^" && \
	patch -p1 -f -N -r- -d "$(dir $@)" < goruntime-boottime-over-monotonic.diff && \
	touch "$@"'

# The tethering support (rootless VPN hotspot / USB tethering) needs a small
# change in github.com/fosrl/olm: MiddleDevice can feed a second kernel TUN
# (Android's tethering test network) into the same WireGuard device, source-
# NATing it onto the tunnel IP. The patched olm files live in olm-patch/ and
# are overlaid onto a staged copy of the module, which is then used through a
# -replace directive, so the module cache itself is never modified.
OLM_PATCH_DIR := $(CURDIR)/olm-patch
OLM_PATCH_FILES := $(shell find "$(OLM_PATCH_DIR)" -type f 2>/dev/null)
OLM_STAGE := $(BUILDDIR)/olm-build

$(OLM_STAGE)/go.mod: export PATH := $(BUILDDIR)/go-$(GO_VERSION)/bin/:$(PATH)
$(OLM_STAGE)/go.mod: $(BUILDDIR)/go-$(GO_VERSION)/.prepared go.mod go.sum $(OLM_PATCH_FILES)
	rm -rf "$(OLM_STAGE)" && mkdir -p "$(OLM_STAGE)/olm" && \
	OLM_DIR=$$(go list -m -f '{{.Dir}}' github.com/fosrl/olm) && \
	cp -a "$$OLM_DIR/." "$(OLM_STAGE)/olm/" && \
	chmod -R u+w "$(OLM_STAGE)/olm" && \
	cp -a "$(OLM_PATCH_DIR)/." "$(OLM_STAGE)/olm/" && \
	cp go.mod "$(OLM_STAGE)/go.mod" && cp go.sum "$(OLM_STAGE)/go.sum" && \
	go mod edit -modfile="$(OLM_STAGE)/go.mod" -replace github.com/fosrl/olm=$(abspath $(OLM_STAGE)/olm)

$(DESTDIR)/libdrivetek-connect-go.so: export PATH := $(BUILDDIR)/go-$(GO_VERSION)/bin/:$(PATH)
$(DESTDIR)/libdrivetek-connect-go.so: $(OLM_STAGE)/go.mod
	OLM_VERSION=$$(go list -m -f '{{.Version}}' github.com/fosrl/olm | sed 's/^v//') && \
	go build -modfile="$(OLM_STAGE)/go.mod" -tags linux -ldflags="-X golang.zx2c4.com/wireguard/ipc.socketDirectory=/data/data/$(ANDROID_PACKAGE_NAME)/cache/wireguard -X main.olmVersionOverride=$$OLM_VERSION -buildid=" -v -trimpath -buildvcs=false -o "$@" -buildmode c-shared

.DELETE_ON_ERROR:
