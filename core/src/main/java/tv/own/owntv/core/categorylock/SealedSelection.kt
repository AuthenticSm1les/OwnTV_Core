package tv.own.owntv.core.categorylock

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * The item this flow holds, each time it belongs to one of [sealedCategoryIds]: a title or channel
 * still on screen after the user locked its category, or after a relock closed it again. Items with
 * no category are never sealed.
 */
fun <T : Any> Flow<T?>.whileSealed(sealedCategoryIds: Flow<Set<Long>>, categoryOf: (T) -> Long?): Flow<T> =
    combine(this, sealedCategoryIds) { item, sealed -> item?.takeIf { categoryOf(it)?.let(sealed::contains) == true } }
        .filterNotNull()

/** Multi-category variant: an item is sealed when any category in [categoryOf] is sealed. */
fun <T : Any> Flow<T?>.whileSealedCategories(sealedCategoryIds: Flow<Set<Long>>, categoryOf: (T) -> Collection<Long>): Flow<T> =
    combine(this, sealedCategoryIds) { item, sealed -> item?.takeIf { categoryOf(it).any(sealed::contains) } }
        .filterNotNull()

/**
 * Empties [selection] while it holds an item of a sealed category, so a VOD hero, details card or show
 * page stops showing a locked title. A selection that moved on in the meantime is kept.
 */
fun <T : Any> CoroutineScope.clearWhenSealed(
    selection: MutableStateFlow<T?>,
    sealedCategoryIds: Flow<Set<Long>>,
    categoryOf: (T) -> Long?,
): Job = launch { selection.whileSealed(sealedCategoryIds, categoryOf).collect { selection.compareAndSet(it, null) } }

/** Multi-category variant of [clearWhenSealed]: clears when any category of the selection is sealed. */
fun <T : Any> CoroutineScope.clearWhenSealedCategories(
    selection: MutableStateFlow<T?>,
    sealedCategoryIds: Flow<Set<Long>>,
    categoryOf: (T) -> Collection<Long>,
): Job = launch { selection.whileSealedCategories(sealedCategoryIds, categoryOf).collect { selection.compareAndSet(it, null) } }
