package com.foodfinder.menu;

/**
 * Transparent freshness classification for lunch / daily menus.
 *
 * <ul>
 *   <li>{@link #VERIFIED_TODAY}: explicitly dated or verified for the exact calendar day.</li>
 *   <li>{@link #WEEKLY_SCHEDULE}: recurring Mon-Fri schedule published by the restaurant.</li>
 *   <li>{@link #FIXED_LUNCH}: permanent lunch / business-lunch offer with serving hours.</li>
 * </ul>
 */
public enum MenuFreshness {
    VERIFIED_TODAY,
    WEEKLY_SCHEDULE,
    FIXED_LUNCH
}
