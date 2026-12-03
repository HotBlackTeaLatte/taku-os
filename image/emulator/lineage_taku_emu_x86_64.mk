# Same pinned Lineage framework and Taku runtime, with Goldfish x86_64 hardware,
# for hosts that run x86_64 Android Emulator images (Windows/Linux x86_64 with WHPX/KVM).
# Custom AOSP images carry no ARM translation, so ARM64-only prebuilts are left out
# (see TAKU_NATIVE_ABI in image/taku-core.mk) and recorded in images.json.
-include vendor/taku/image/emulator/build-options.mk
# The locked Google services/apps are ARM64-only; build.sh enforces this as well.
TAKU_INCLUDE_GOOGLE_APPS := false
TAKU_NATIVE_ABI := x86_64
WITH_ADB_INSECURE := true
TARGET_NO_KERNEL_OVERRIDE := true
TARGET_NO_RECOVERY := true
TARGET_SCREEN_WIDTH := 1080
TARGET_SCREEN_HEIGHT := 2424
BOARD_EMULATOR_DYNAMIC_PARTITIONS_SIZE := 6442450944

$(call inherit-product, device/generic/goldfish/64bitonly/product/sdk_phone64_x86_64.mk)
$(call inherit-product, vendor/lineage/config/common_full_phone.mk)
$(call inherit-product, vendor/taku/image/taku-core.mk)

# Live Talk attaches this effect to its VOICE_COMMUNICATION AudioRecord session.
PRODUCT_PACKAGES += libaudiopreprocessing

PRODUCT_NAME := lineage_taku_emu_x86_64
PRODUCT_DEVICE := taku_emu64x
PRODUCT_BRAND := Taku
PRODUCT_MODEL := Taku Lineage Island Development x86_64
PRODUCT_MANUFACTURER := Taku
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.taku.image.target=emulator

# A developer image must never consume the Pixel OTA feed.
PRODUCT_SYSTEM_EXT_PROPERTIES += lineage.updater.uri=http://127.0.0.1:9/emulator-no-ota

# Shared cloud source trees may include Pixel vendor blobs (e.g. vendor/google/tokay)
# whose ARM64-only Rust prebuilts fail Soong analysis on x86_64.
PRODUCT_SOURCE_ROOT_DIRS += -vendor/google
