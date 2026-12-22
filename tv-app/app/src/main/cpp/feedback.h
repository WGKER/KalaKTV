#pragma once
#include "cherryavp/avp_afe_howling.h"

// Keep the Android signal path and the closed-loop tests on the same tuning.
static inline avp_afe_howling_t *feedback_open(uint32_t rate) {
    avp_afe_howling_config_t config = {
        .sample_rate = rate, .channels = 1, .max_notches = 1,
        .papr_th = 16, .phpr_th = 14, .pnpr_th = 12, .notch_q = 18, .enable = 1
    };
    avp_afe_howling_t *h = NULL;
    return avp_afe_howling_open(&config, &h) == AVP_OK ? h : NULL;
}
