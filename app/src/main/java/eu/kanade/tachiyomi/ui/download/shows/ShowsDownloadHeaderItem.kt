package eu.kanade.tachiyomi.ui.download.shows

import android.view.View
import androidx.recyclerview.widget.RecyclerView
import eu.davidea.flexibleadapter.FlexibleAdapter
import eu.davidea.flexibleadapter.items.AbstractExpandableHeaderItem
import eu.davidea.flexibleadapter.items.IFlexible
import eu.kanade.tachiyomi.R

data class ShowsDownloadHeaderItem(
    val id: Long,
    val name: String,
    val size: Int,
) : AbstractExpandableHeaderItem<ShowsDownloadHeaderHolder, ShowsDownloadItem>() {

    override fun getLayoutRes(): Int {
        return R.layout.download_header
    }

    override fun createViewHolder(
        view: View,
        adapter: FlexibleAdapter<IFlexible<RecyclerView.ViewHolder>>,
    ): ShowsDownloadHeaderHolder {
        return ShowsDownloadHeaderHolder(view, adapter)
    }

    override fun bindViewHolder(
        adapter: FlexibleAdapter<IFlexible<RecyclerView.ViewHolder>>,
        holder: ShowsDownloadHeaderHolder,
        position: Int,
        payloads: List<Any?>?,
    ) {
        holder.bind(this)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ShowsDownloadHeaderItem

        if (id != other.id) return false
        if (name != other.name) return false
        if (size != other.size) return false
        if (subItemsCount != other.subItemsCount) return false
        if (subItems !== other.subItems) return false

        return true
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + size
        result = 31 * result + subItems.hashCode()
        return result
    }

    /**
     * This source's downloads matching [query] by source, title or episode name,
     * or null when there are none.
     */
    fun filter(query: String): ShowsDownloadHeaderItem? {
        if (name.contains(query, ignoreCase = true)) return this
        val matches = subItems.filter {
            it.download.anime.title.contains(query, ignoreCase = true) ||
                it.download.episode.name.contains(query, ignoreCase = true)
        }
        if (matches.isEmpty()) return null
        return ShowsDownloadHeaderItem(id, name, matches.size).apply {
            addSubItems(0, matches.map { ShowsDownloadItem(it.download, this) })
        }
    }

    init {
        isHidden = false
        isExpanded = true
        isSelectable = false
    }
}
