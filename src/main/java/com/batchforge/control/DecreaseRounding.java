package com.batchforge.control;

/**
 * How a multiplicative decrease is rounded to a whole number of slots.
 * <ul>
 *   <li>{@code FLOOR}: {@code floor(limit x factor)}. Over-reacts at small limits: 3 x 0.5 becomes 1, a 67% cut.</li>
 *   <li>{@code CEIL}: {@code min(limit - 1, ceil(limit x factor))}. 3 x 0.5 becomes 2; always drops by at least one.</li>
 * </ul>
 */
public enum DecreaseRounding {
    FLOOR,
    CEIL
}
