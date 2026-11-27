package com.eneko.dyno.core.cli

import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.physics.Analysis
import com.eneko.dyno.core.report.TextReport
import java.io.File

/** Vuelve a analizar un .json exportado por la app e imprime el informe: `Reanalyze sesion.json`. */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Uso: Reanalyze <sesion.json>" }
    val s = Session.fromJson(File(args[0]).readText())
    println(TextReport.build(s, Analysis.analyze(s)))
}
