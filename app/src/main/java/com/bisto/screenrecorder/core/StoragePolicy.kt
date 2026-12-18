package com.bisto.screenrecorder.core

/**
 * Pure storage-accounting and auto-delete policy for the recording
 * library. Deliberately decoupled from MediaStore: the integrator maps
 * each recording to an [Item] (name, sizeBytes, dateAddedSec * 1000)
 * and passes the favorite names from the repository, then deletes
 * whatever [selectForAutoDelete] returns. Nothing here touches disk.
 */
object StoragePolicy {

    /** One recording, reduced to what the policy needs. */
    data class Item(
        val name: String,
        val sizeBytes: Long,
        val dateAddedMs: Long,
    )

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Sum of sizes; negative sizes count as 0 and the sum saturates. */
    fun totalBytes(items: List<Item>): Long {
        var total = 0L
        for (item in items) {
            val size = item.sizeBytes.coerceAtLeast(0)
            total = if (Long.MAX_VALUE - total < size) Long.MAX_VALUE else total + size
        }
        return total
    }

    /**
     * The [n] largest items, biggest first. Ties break by newest, then
     * name, so the result is deterministic. `n <= 0` yields empty.
     */
    fun largest(items: List<Item>, n: Int): List<Item> {
        if (n <= 0) return emptyList()
        return items
            .sortedWith(
                compareByDescending<Item> { it.sizeBytes }
                    .thenByDescending { it.dateAddedMs }
                    .thenBy { it.name }
            )
            .take(n)
    }

    /**
     * Which items auto-delete should remove. Pure selection — the
     * caller performs (and confirms) the actual deletion.
     *
     * Semantics: the two rules are a **union**. An item is selected if
     * either enabled rule matches it:
     *
     * - Age rule ([olderThanDays] != null and >= 0): the item was added
     *   strictly before `nowMs - olderThanDays` days. `0` therefore
     *   selects everything added before [nowMs].
     * - Count rule ([keepLastN] != null): the item is not among the
     *   [keepLastN] newest items. `keepLastN = 0` selects everything
     *   the favorites rule does not protect; a negative value is
     *   treated as 0.
     *
     * Favorites (matched by [Item.name] against [favorites]) are never
     * selected, and they do not consume keep-last slots: the count rule
     * ranks only non-favorite items, so retained items can exceed
     * [keepLastN] by the number of favorites. This errs toward deleting
     * less, never more.
     *
     * A null [olderThanDays] disables the age rule (a negative value
     * also disables it); a null [keepLastN] disables the count rule.
     * With both disabled the result is empty.
     *
     * The result is ordered oldest first (ties by name), i.e. in the
     * order a caller would naturally delete.
     */
    fun selectForAutoDelete(
        items: List<Item>,
        olderThanDays: Int?,
        keepLastN: Int?,
        nowMs: Long,
        favorites: Set<String>,
    ): List<Item> {
        if (items.isEmpty()) return emptyList()
        if (olderThanDays == null && keepLastN == null) return emptyList()

        // Index-based selection so duplicate-valued items stay distinct.
        val selected = mutableSetOf<Int>()

        if (olderThanDays != null && olderThanDays >= 0) {
            val cutoffMs = nowMs - olderThanDays.toLong() * DAY_MS
            items.forEachIndexed { index, item ->
                if (item.name !in favorites && item.dateAddedMs < cutoffMs) {
                    selected += index
                }
            }
        }

        if (keepLastN != null) {
            val keep = keepLastN.coerceAtLeast(0)
            val ranked = items.indices
                .filter { items[it].name !in favorites }
                .sortedWith(
                    compareByDescending<Int> { items[it].dateAddedMs }
                        .thenBy { items[it].name }
                )
            selected += ranked.drop(keep)
        }

        return selected
            .map { items[it] }
            .sortedWith(compareBy<Item> { it.dateAddedMs }.thenBy { it.name })
    }

    /**
     * True when free space has dropped below [thresholdBytes] (strictly
     * below; exactly at the threshold does not warn). A non-positive
     * threshold disables the warning. Negative [freeBytes] (unknown /
     * error reading) counts as 0, i.e. it warns.
     */
    fun shouldWarnFreeSpace(freeBytes: Long, thresholdBytes: Long): Boolean {
        if (thresholdBytes <= 0) return false
        return freeBytes.coerceAtLeast(0) < thresholdBytes
    }
}
