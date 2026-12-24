package com.goodcontent.footprintsanddeathechoes.domain

import java.util.UUID

data class AnnotationViewResult(
    val annotations: List<TraceAnnotation>,
    val unseenCount: Int,
    val viewer: UUID?,
)
