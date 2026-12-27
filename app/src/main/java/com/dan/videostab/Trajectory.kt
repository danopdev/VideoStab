package com.dan.videostab

class Trajectory(val x: List<Double>, val y: List<Double>, val a: List<Double>) {
    val size: Int
        get() = x.size
}


fun List<Double>.distribute(): List<Double> {
    if (size <= 1) return toList()
    val result = mutableListOf<Double>()
    val first = this.first()
    val last = this.last()
    for (index in this.indices) result.add( first + (last - first) * index / (size - 1) )
    return result.toList()
}


fun List<Double>.movingAverage(windowSize: Int): List<Double> {
    if (isEmpty()) return emptyList()
    val prefix = DoubleArray(size + 1)
    for (i in indices) {
        prefix[i + 1] = prefix[i] + this[i]
    }
    val result = ArrayList<Double>(size)
    for (i in indices) {
        val from = if (i >= windowSize) (i - windowSize) else 0
        val to = if ((i + windowSize) < size) (i + windowSize) else (size - 1)
        val count = to - from + 1
        result.add((prefix[to + 1] - prefix[from]) / count)
    }
    return result
}