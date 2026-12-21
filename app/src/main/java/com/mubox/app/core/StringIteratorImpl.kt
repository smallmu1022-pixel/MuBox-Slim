package com.mubox.app.core

/** sing-ffi 已删除 StringIterator；保留文件避免历史引用，勿再使用。 */
internal class StringIteratorImpl(private val list: List<String>) {
    private var index = 0
    fun hasNext(): Boolean = index < list.size
    fun next(): String = list[index++]
    fun len(): Int = list.size
}
