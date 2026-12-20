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
    val result = mutableListOf<Double>()

    for(i in this.indices) {
        var sum = 0.0
        val from = if (i >= windowSize) (i - windowSize) else 0
        val to = if ((i + windowSize) < size) (i + windowSize) else (size - 1)
        val count = to - from + 1
        for(j in from..to) sum += this[j]
        result.add(sum / count)
    }

    return result.toList()
}