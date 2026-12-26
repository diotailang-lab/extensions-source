package eu.kanade.tachiyomi.extension.zh.manjiemao

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

internal class QueryFilter(
    displayName: String,
    private val entries: List<Pair<String, String>>,
) : Filter.Select<String>(displayName, entries.map { it.first }.toTypedArray()) {
    val value: String
        get() = entries[state].second
}

internal fun buildFilters(): FilterList = FilterList(
    QueryFilter("排序", ORDER_VALUES),
    QueryFilter("分类", listOf("全部" to "") + CATEGORIES),
    QueryFilter("状态", listOf("全部" to "", "连载中" to "1", "已完结" to "2")),
    QueryFilter("地区", listOf("全部" to "", "国漫" to "CN", "韩漫" to "KOR", "日漫" to "JP")),
)

private val ORDER_VALUES = listOf(
    "人气" to "hot",
    "更新日" to "update",
    "创建日" to "create",
)

private val CATEGORIES = listOf(
    "热血" to "10023",
    "动作" to "10125",
    "武侠" to "10139",
    "科幻" to "10181",
    "恐怖" to "10185",
    "宫斗" to "10229",
    "社会" to "10239",
    "其它" to "10261",
    "惊奇" to "10322",
    "蔷薇" to "10421",
    "男神" to "10444",
    "渡之鸟" to "10476",
    "燃向" to "10479",
    "陈岚" to "10487",
    "韩漫" to "10494",
    "三次元" to "10550",
    "特种兵" to "10559",
    "小僵尸" to "10561",
    "致郁" to "10683",
    "异族" to "10705",
    "探案" to "10710",
    "系统" to "10722",
    "职场" to "10904",
    "豪快" to "10942",
    "妖怪" to "10944",
    "兄弟情" to "10950",
    "男生" to "11085",
    "架空" to "11202",
    "长条" to "11243",
)
