package tv.own.owntv.core.live

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.matchName
import tv.own.owntv.core.sports.ChannelFacets

/** Logical channel grouping: one list row, all variants kept for the Sources menu. */
class ChannelGroupingTest {

    private fun ch(
        id: Long,
        name: String,
        sourceId: Long = 1,
        sortOrder: Int = 0,
        epgId: String? = null,
        categoryId: Long? = null,
    ) = ChannelEntity(
        id = id, sourceId = sourceId, categoryId = categoryId, name = name, streamUrl = "http://x/$id",
        epgChannelId = epgId, remoteId = "$id", sortOrder = sortOrder,
    )

    @Test
    fun `quality and source variants of one channel collapse to one row`() {
        val list = listOf(
            ch(1, "ES| Movistar Plus+ 4K", sourceId = 1, sortOrder = 1),
            ch(2, "ES| Movistar Plus+ FHD", sourceId = 1, sortOrder = 2),
            ch(3, "Movistar Plus+ HD", sourceId = 2, sortOrder = 5),
            ch(4, "ES| DAZN 1", sourceId = 1, sortOrder = 3),
            ch(5, "Movistar Plus+ HEVC", sourceId = 1, sortOrder = 4),
        )
        val groups = ChannelGrouping.groups(list, sourceOrder = listOf(1L, 2L))
        assertEquals(2, groups.size)
        val movistar = groups.first { it.key!!.contains("movistar") }
        assertEquals(4, movistar.variants.size)
        assertEquals(1L, movistar.primary.id)
        val collapsed = ChannelGrouping.collapse(list, sourceOrder = listOf(1L, 2L))
        assertEquals(listOf(1L, 4L), collapsed.map { it.id })
    }

    @Test
    fun `collapsing keeps every variant available for Sources`() {
        val list = listOf(
            ch(1, "ES| DAZN LaLiga FHD", sourceId = 1),
            ch(2, "DAZN LaLiga HD", sourceId = 2),
            ch(3, "ES| DAZN LaLiga 4K", sourceId = 1),
        )
        val collapsed = ChannelGrouping.collapse(list, sourceOrder = listOf(1L, 2L))
        assertEquals(1, collapsed.size)
        val variants = ChannelGrouping.variantsOf(collapsed.single(), list, sourceOrder = listOf(1L, 2L))
        assertEquals(setOf(1L, 2L, 3L), variants.map { it.id }.toSet())
        assertEquals(setOf("http://x/1", "http://x/2", "http://x/3"), variants.map { it.streamUrl }.toSet())
        val primary = ChannelFacets.of(collapsed.single().matchName)
        assertTrue(variants.all { ChannelVersionRules.same(primary, null, ChannelFacets.of(it.matchName), null) })
        // The input rows are untouched, so ChannelVersions still sees every source row.
        assertEquals(listOf(1L, 2L, 3L), list.map { it.id })
    }

    @Test
    fun `different countries and different channels never collapse`() {
        val list = listOf(
            ch(1, "ES| DAZN 1"),
            ch(2, "AR| DAZN 1"),
            ch(3, "ES| DAZN 2"),
            ch(4, "TV"),
            ch(5, "TV"),
        )
        assertEquals(5, ChannelGrouping.collapse(list).size)
        assertNotEquals(ChannelGrouping.groupKey(list[0]), ChannelGrouping.groupKey(list[1]))
        assertNull(ChannelGrouping.groupKey(list[3]))
    }

    @Test
    fun `short names group only when they carry the same guide id`() {
        val sameGuide = listOf(ch(1, "TV", epgId = "tv.dz"), ch(2, "TV HD", epgId = "TV.DZ"))
        assertEquals(1, ChannelGrouping.collapse(sameGuide).size)
        val noGuide = listOf(ch(1, "TV"), ch(2, "TV"))
        assertEquals(2, ChannelGrouping.collapse(noGuide).size)
    }

    @Test
    fun `primary prefers guide data and favourites, then picture quality and source order`() {
        val low = ch(1, "Channel One HD", sourceId = 2, sortOrder = 1)
        val high = ch(2, "Channel One 4K", sourceId = 2, sortOrder = 2, epgId = "one")
        val firstSource = ch(3, "Channel One FHD", sourceId = 1, sortOrder = 9)
        val all = listOf(low, high, firstSource)
        // Picture quality first: 4K wins over FHD despite the later playlist.
        assertEquals(2L, ChannelGrouping.pickPrimary(all, sourceOrder = listOf(1L, 2L)).id)
        // Favourite/guide preference comes first, preserving the user's favourite row and guide mapping.
        assertEquals(1L, ChannelGrouping.pickPrimary(all, sourceOrder = listOf(1L, 2L)) { it.id == 1L }.id)
        // Without quality differences, the user's playlist order wins.
        val equal = listOf(ch(4, "Channel Two", sourceId = 2), ch(5, "Channel Two", sourceId = 1))
        assertEquals(5L, ChannelGrouping.pickPrimary(equal, sourceOrder = listOf(1L, 2L)).id)
    }

    @Test
    fun `paging wrapper hides later-page duplicates and clears on refresh`() = runBlocking {
        val rows = listOf(
            ch(1, "Movistar Plus+ 4K"), ch(2, "Movistar Plus+ FHD"), ch(3, "DAZN 1"),
            ch(4, "Movistar Plus+ HD"), ch(5, "DAZN 1 HD"),
        )
        var pageLoads = 0
        val delegate = object : PagingSource<Int, ChannelEntity>() {
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> {
                pageLoads++
                val start = params.key ?: 0
                val size = params.loadSize.coerceAtMost(3)
                val end = (start + size).coerceAtMost(rows.size)
                return LoadResult.Page(rows.subList(start, end), prevKey = null, nextKey = end.takeIf { it < rows.size })
            }
            override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null
        }
        val paging = GroupingPagingSource(delegate, sourceOrder = listOf(1L))
        val first = paging.load(LoadParams.Refresh(null, 3, false)) as LoadResult.Page
        assertEquals(listOf(1L, 3L), first.data.map { it.id })
        assertEquals(listOf(1, 2), first.data.map { it.number })
        val second = paging.load(LoadParams.Append(first.nextKey!!, 3, false)) as LoadResult.Page
        assertEquals(emptyList<Long>(), second.data.map { it.id })
        val refreshed = paging.load(LoadParams.Refresh(null, 5, false)) as LoadResult.Page
        assertEquals(listOf(1L, 3L), refreshed.data.map { it.id })
        assertEquals(listOf(1, 2), refreshed.data.map { it.number })
        assertTrue(pageLoads >= 3)
    }

    @Test
    fun `grouped rows are numbered sequentially with no gaps`() {
        val rows = listOf(ch(10, "One 4K", sortOrder = 1), ch(20, "Two HD", sortOrder = 2), ch(30, "Three HD", sortOrder = 3))
        assertEquals(listOf(1, 2, 3), ChannelGrouping.numberSequentially(rows).map { it.number })
        assertEquals(listOf(10L, 20L, 30L), ChannelGrouping.numberSequentially(rows).map { it.id })
    }
}
