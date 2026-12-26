package com.uber.pricing.surge;

import java.util.Map;

/**
 * The surge of a whole city at one moment, as stored in Redis under {@code surge:{BLR}}.
 *
 * @param atMs     when it was calculated (Unix time)
 * @param known    false when too few drivers were heard of to say anything: everything is at the normal price then
 * @param percents hexagon -> percent, only those above 100
 */
record SurgeMap(long atMs, boolean known, Map<String, Integer> percents) {
}
