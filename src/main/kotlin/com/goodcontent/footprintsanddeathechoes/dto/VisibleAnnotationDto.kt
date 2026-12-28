package com.goodcontent.footprintsanddeathechoes.dto

data class VisibleAnnotationDto(
    val id: String,
    val text: String,
    val icon: String,
    val color: Int,
    val x: Int,
    val y: Int,
    val z: Int,
    val team: String,
    val revision: Int,
    val seen: Boolean,
    val canEdit: Boolean = false,
    val hasEcho: Boolean = false,
    val echoRevision: Int = if (hasEcho) revision else 0,
) {
    init {
        require(revision >= 0) { "annotation revision is invalid" }
        require(if (hasEcho) revision > 0 && echoRevision == revision else echoRevision == 0) {
            "annotation echo advertisement does not match its note revision"
        }
    }
}
