/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * dodge (OnePlus 13) haptic profile selector — YAAP sm8650-common style.
 * Tables are keyed with AOSP Effect IDs 0-5 (perform) and 0-8 (compose
 * primitives, masked 0x8000). Profiles:
 *   richtap | crisp | gentle | op13crisp (default) | op13gentle
 * op13crisp/op13gentle are dodge stock def/soft waveforms. perform() tables
 * are keyed by AOSP IDs 0-5 but loaded from the ColorOS bins stock plays for
 * those scenes (CLICK/TICK=2, DOUBLE_CLICK=315, THUD=1, POP=7, HEAVY_CLICK=6)
 * so icon taps, FP confirm, and long-press match OOS. Compose primitives use
 * the same map via primitives_op13*.
 *
 * Two stepless intensities scale what the HAL plays, in the stock units where
 * 2400 is full drive (StepLessVibrationUtils, LuXun motor):
 *   persist.sys.haptic_touch_strength: 800..2400, default 2000
 *   persist.sys.haptic_vib_strength:   700..2400, default 2400
 * The defaults are neutral, they leave the HAL magnitude exactly as it is.
 */

#include "effect.h"

#include <android-base/properties.h>
#include <algorithm>
#include <string>

#define ARRAY_SIZE(a) (sizeof(a) / sizeof(*(a)))

#include "standard_effect.h"
#include "yaap_haptic_profiles.h"
#include "op13_stock_effects.h"
#include "primitive_effect.h"
#include "generated_primitive_profiles.h"
#include "op13_stock_primitives.h"

const struct effect_stream* get_effect_stream(uint32_t effect_id) {
    using android::base::GetProperty;

    size_t i;
    std::string profile = GetProperty("persist.sys.haptic_profile", "op13crisp");

    if ((effect_id & 0x8000) != 0) {
        effect_id = effect_id & 0x7fff;
        const struct effect_stream* selected = primitives_op13def;
        size_t size = ARRAY_SIZE(primitives_op13def);

        /* op13* use dodge stock primitives; crisp/gentle stay YAAP-generic. */
        if (profile == "richtap") {
            selected = primitives;
            size = ARRAY_SIZE(primitives);
        } else if (profile == "crisp") {
            selected = primitives_crisp;
            size = ARRAY_SIZE(primitives_crisp);
        } else if (profile == "gentle") {
            selected = primitives_gentle;
            size = ARRAY_SIZE(primitives_gentle);
        } else if (profile == "op13gentle" || profile == "op13soft") {
            selected = primitives_op13soft;
            size = ARRAY_SIZE(primitives_op13soft);
        }

        for (i = 0; i < size; i++)
            if (effect_id == selected[i].effect_id) return &selected[i];
        return nullptr;
    }

    const struct effect_stream* selected = effects_op13def;
    size_t size = ARRAY_SIZE(effects_op13def);

    if (profile == "richtap") {
        selected = effects;
        size = ARRAY_SIZE(effects);
    } else if (profile == "crisp") {
        selected = effects_crisp;
        size = ARRAY_SIZE(effects_crisp);
    } else if (profile == "gentle") {
        selected = effects_gentle;
        size = ARRAY_SIZE(effects_gentle);
    } else if (profile == "op13gentle" || profile == "op13soft") {
        selected = effects_op13soft;
        size = ARRAY_SIZE(effects_op13soft);
    }

    for (i = 0; i < size; i++)
        if (effect_id == selected[i].effect_id) return &selected[i];
    return nullptr;
}

int16_t scale_effect_magnitude(uint32_t intensity, int16_t magnitude) {
    using android::base::GetIntProperty;

    constexpr int kStrengthMax = 2400;
    constexpr int kTouchMin = 800, kTouchDefault = 2000;
    constexpr int kVibrationMin = 700, kVibrationDefault = 2400;

    int strength, neutral;
    if (intensity == EFFECT_INTENSITY_VIBRATION) {
        neutral = kVibrationDefault;
        strength = GetIntProperty("persist.sys.haptic_vib_strength", neutral, kVibrationMin,
                                  kStrengthMax);
    } else {
        neutral = kTouchDefault;
        strength = GetIntProperty("persist.sys.haptic_touch_strength", neutral, kTouchMin,
                                  kStrengthMax);
    }

    /* 0x7fff is the driver's full Vmax and what EffectStrength::STRONG already plays at. */
    return std::clamp(magnitude * strength / neutral, 1, INT16_MAX);
}
