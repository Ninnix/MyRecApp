#include "stabilize.h"
#include "StabilizationMotion.h"
#include <math.h>

/* YouRec expresses translation around the picture center, MyRec around
 * the top left. The Android tracker returns only the inlier count. */
YRMotion yr_estimate_motion(const uint8_t *a, const uint8_t *b, int w, int h) {
    float m[5];
    if (!yr_camera_similarity(a, b, w, h, m))
        return (YRMotion){0};
    return (YRMotion){
        .x = (m[0] - 1) * w / 2 - m[1] * h / 2 + m[2],
        .y = m[1] * w / 2 + (m[0] - 1) * h / 2 + m[3],
        .angle = atan2(m[1], m[0]),
        .logScale = log(hypot(m[0], m[1])),
        .inlierRatio = NAN,
        .inliers = (int)m[4],
        .valid = 1,
    };
}
