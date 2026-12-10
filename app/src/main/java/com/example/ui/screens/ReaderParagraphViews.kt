package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.domain.ReadingTrackingState
import com.example.domain.ScriptDirectionDetector
import com.example.domain.Sentence
import com.example.ui.components.AtelierCard
import com.example.ui.theme.ArabicSansFamily
import com.example.ui.theme.FrenchSerifFamily
import com.example.ui.theme.LocalEcouteAtelierColors
import com.example.ui.theme.UiSansFamily
import com.example.ui.theme.withTabularNumbers
import kotlin.math.abs

enum class ParagraphPresentationMode {
    CURRENT_CARD,
    FLAT_A,
    ACTIVE_HIGHLIGHT_B
}

internal enum class WordHighlightVisualState {
    UNREAD,
    READ,
    CURRENT
}

@Immutable
internal data class ParagraphWordSpan(
    val word: String,
    val sentenceIndex: Int,
    val startInParagraph: Int,
    val endInParagraph: Int,
    val startInSentence: Int,
    val endInSentence: Int
)

@Immutable
internal data class ParagraphSentenceSpan(
    val sentenceIndex: Int,
    val sentenceId: Long,
    val startInParagraph: Int,
    val endInParagraph: Int
)

@Immutable
internal data class PreparedParagraphText(
    val annotatedString: AnnotatedString,
    val sentences: List<ParagraphSentenceSpan>,
    val words: List<ParagraphWordSpan>
)

private fun hasSameTextLayoutGeometry(
    previous: TextLayoutResult?,
    current: TextLayoutResult
): Boolean {
    if (previous == null ||
        previous.layoutInput.text != current.layoutInput.text ||
        previous.layoutInput.style != current.layoutInput.style ||
        previous.layoutInput.placeholders != current.layoutInput.placeholders ||
        previous.layoutInput.constraints != current.layoutInput.constraints ||
        previous.layoutInput.maxLines != current.layoutInput.maxLines ||
        previous.layoutInput.softWrap != current.layoutInput.softWrap ||
        previous.layoutInput.overflow != current.layoutInput.overflow ||
        previous.size != current.size ||
        previous.lineCount != current.lineCount
    ) return false

    return (0 until current.lineCount).all { line ->
        abs(previous.getLineTop(line) - current.getLineTop(line)) < 0.01f &&
            abs(previous.getLineBottom(line) - current.getLineBottom(line)) < 0.01f &&
            abs(previous.getLineLeft(line) - current.getLineLeft(line)) < 0.01f &&
            abs(previous.getLineRight(line) - current.getLineRight(line)) < 0.01f
    }
}

internal val ReadHighlightedWordsKey = SemanticsPropertyKey<List<String>>("ReadHighlightedWords")
internal val CurrentHighlightedWordKey = SemanticsPropertyKey<String?>("CurrentHighlightedWord")

internal var SemanticsPropertyReceiver.readHighlightedWords by ReadHighlightedWordsKey
internal var SemanticsPropertyReceiver.currentHighlightedWord by CurrentHighlightedWordKey

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ReaderParagraphItem(
    paragraphIndex: Int,
    paragraphSentences: List<Sentence>,
    isArabicSource: Boolean,
    isActiveParagraph: Boolean,
    isSelectedParagraph: Boolean,
    isLastParagraph: Boolean,
    activeSentenceIdx: Int,
    trackingState: ReadingTrackingState,
    isTrackingThisChapter: Boolean,
    showInlineTranslations: Boolean,
    isParagraphTranslating: Boolean,
    cachedParagraphTranslation: String?,
    revealedSentenceIds: Set<Long>,
    readerFontSizeSp: Float,
    readerLineHeightMultiplier: Float,
    presentationMode: ParagraphPresentationMode,
    onSelectParagraph: (Int) -> Unit,
    onTranslateOrToggleParagraph: (Int, List<Sentence>) -> Unit,
    onWordTapped: (String, Sentence) -> Unit,
    onPlayFromSentence: (Sentence) -> Unit,
    onSaveParagraphVocab: (List<Sentence>, String) -> Unit,
    onSaveSentenceVocab: (Sentence, String) -> Unit,
    onActiveLinePositioned: (ActiveReadingLineAnchor) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val atelier = LocalEcouteAtelierColors.current
    val density = LocalDensity.current
    val allParagraphRevealed = paragraphSentences.all {
        showInlineTranslations || it.id in revealedSentenceIds
    }
    val showParagraphTranslation = !isArabicSource && (
        showInlineTranslations || paragraphSentences.any { it.id in revealedSentenceIds }
    )
    val currentSentence = paragraphSentences.firstOrNull { it.sentenceIndex == activeSentenceIdx }
    val effectiveOriginalFontSp = readerFontSizeSp.coerceIn(18f, 30f)
    val effectiveLineMultiplier = readerLineHeightMultiplier.coerceIn(1.3f, 2.2f)
    val translationFontSp = (effectiveOriginalFontSp - 3f).coerceIn(15f, 26f)

    var itemRootCoords: LayoutCoordinates? = remember(paragraphIndex) { null }
    var textTopInItemPx by remember(paragraphIndex) { mutableFloatStateOf(0f) }

    val innerBody: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Aligned paragraph header row: single Arabic number + 48dp icon-only translate button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isActiveParagraph && presentationMode != ParagraphPresentationMode.CURRENT_CARD) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(atelier.readerSageAccent)
                        )
                    }
                    Text(
                        text = stringResource(R.string.reader_paragraph_number, paragraphIndex + 1),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = UiSansFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        ).withTabularNumbers(),
                        color = if (isActiveParagraph) atelier.readerSageAccent else atelier.readerMetaText
                    )
                }

                if (!isArabicSource) {
                    ParagraphTranslateIconButton(
                        isTranslating = isParagraphTranslating,
                        hasTranslation = !cachedParagraphTranslation.isNullOrBlank(),
                        isTranslationVisible = allParagraphRevealed,
                        autoInlineEnabled = showInlineTranslations,
                        onClick = { onTranslateOrToggleParagraph(paragraphIndex, paragraphSentences) },
                        modifier = Modifier.testTag("translate_paragraph_$paragraphIndex")
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            val isArabicParagraph = remember(isArabicSource, paragraphSentences) {
                isArabicSource || ScriptDirectionDetector.isArabicText(
                    paragraphSentences.joinToString(" ") { it.originalText }
                )
            }
            var paragraphTextLayout by remember(paragraphIndex) { mutableStateOf<TextLayoutResult?>(null) }

            val prepared = remember(paragraphSentences) {
                buildPreparedParagraphText(paragraphSentences)
            }

            // Report exact line coordinates of the active spoken word to the single scroll coordinator.
            LaunchedEffect(
                isActiveParagraph,
                activeSentenceIdx,
                trackingState.activeWordStartChar,
                paragraphTextLayout,
                textTopInItemPx,
                prepared
            ) {
                if (!isActiveParagraph) return@LaunchedEffect
                val layout = paragraphTextLayout ?: return@LaunchedEffect
                val textLen = prepared.annotatedString.length
                if (textLen <= 0 || layout.lineCount <= 0) return@LaunchedEffect

                val sentenceSpan = prepared.sentences.firstOrNull { it.sentenceIndex == activeSentenceIdx }
                val rawAnchorChar = when {
                    sentenceSpan != null &&
                        trackingState.activeSentenceIndex == activeSentenceIdx &&
                        trackingState.activeWordStartChar >= 0 ->
                        sentenceSpan.startInParagraph + trackingState.activeWordStartChar
                    sentenceSpan != null -> sentenceSpan.startInParagraph
                    else -> 0
                }
                val safeChar = rawAnchorChar.coerceIn(0, textLen - 1)
                val lineIndex = layout.getLineForOffset(safeChar)

                onActiveLinePositioned(
                    ActiveReadingLineAnchor(
                        paragraphIndex = paragraphIndex,
                        lineIndex = lineIndex,
                        lineTopInItemPx = textTopInItemPx + layout.getLineTop(lineIndex),
                        lineBottomInItemPx = textTopInItemPx + layout.getLineBottom(lineIndex)
                    )
                )
            }

            CompositionLocalProvider(
                LocalLayoutDirection provides if (isArabicParagraph) LayoutDirection.Rtl else LayoutDirection.Ltr
            ) {
                val readWordBg = atelier.wordReadHighlightBg
                val currentWordBg = atelier.wordHighlightBg
                val fontSizePx = with(density) { effectiveOriginalFontSp.sp.toPx() }
                val cornerRadiusPx = with(density) { 4.dp.toPx() }

                val highlightedWordStates = remember(
                    prepared,
                    trackingState.sessionId,
                    trackingState.sessionStartSentenceIndex,
                    trackingState.activeSentenceIndex,
                    trackingState.activeWordStartChar,
                    trackingState.activeWordEndChar,
                    trackingState.reachedWordEndCharInSentence,
                    isTrackingThisChapter
                ) {
                    resolveParagraphWordHighlightStates(
                        prepared = prepared,
                        tracking = trackingState,
                        isTrackingThisChapter = isTrackingThisChapter
                    )
                }

                val semanticReadWords = remember(prepared, highlightedWordStates) {
                    if (highlightedWordStates.isEmpty()) {
                        emptyList()
                    } else {
                        prepared.words.indices
                            .filter { idx -> highlightedWordStates[idx] == WordHighlightVisualState.READ }
                            .map { idx -> prepared.words[idx].word }
                    }
                }
                val semanticCurrentWord = remember(prepared, highlightedWordStates) {
                    val currentIdx = highlightedWordStates.indexOfFirst { it == WordHighlightVisualState.CURRENT }
                    if (currentIdx >= 0) prepared.words[currentIdx].word else null
                }

                Text(
                    text = prepared.annotatedString,
                    onTextLayout = { layout ->
                        // Text can report the same layout again after any recomposition. Avoid
                        // writing a fresh TextLayoutResult into snapshot state unless its actual
                        // geometry changed; otherwise Compose repeatedly remeasures this item.
                        if (!hasSameTextLayoutGeometry(paragraphTextLayout, layout)) {
                            paragraphTextLayout = layout
                        }
                    },
                    style = TextStyle(
                        fontFamily = if (isArabicParagraph) ArabicSansFamily else FrenchSerifFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = effectiveOriginalFontSp.sp,
                        lineHeight = (effectiveOriginalFontSp * effectiveLineMultiplier).sp,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Start
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coords ->
                            val root = itemRootCoords
                            if (root != null && root.isAttached && coords.isAttached) {
                                val topInItem = root.localPositionOf(coords, Offset.Zero).y
                                if (abs(topInItem - textTopInItemPx) > 0.5f) {
                                    textTopInItemPx = topInItem
                                }
                            }
                        }
                        .drawBehind {
                            val layout = paragraphTextLayout ?: return@drawBehind
                            if (highlightedWordStates.isEmpty() || layout.layoutInput.text.isEmpty()) {
                                return@drawBehind
                            }
                            val corner = CornerRadius(cornerRadiusPx, cornerRadiusPx)
                            for (i in prepared.words.indices) {
                                val visualState = highlightedWordStates[i]
                                if (visualState == WordHighlightVisualState.UNREAD) continue
                                val bgColor = if (visualState == WordHighlightVisualState.CURRENT) {
                                    currentWordBg
                                } else {
                                    readWordBg
                                }
                                val span = prepared.words[i]
                                val boxes = computeWordHighlightBoxes(
                                    layout = layout,
                                    startInParagraph = span.startInParagraph,
                                    endInParagraph = span.endInParagraph,
                                    fontSizePx = fontSizePx
                                )
                                for (box in boxes) {
                                    drawRoundRect(
                                        color = bgColor,
                                        topLeft = Offset(box.left, box.top),
                                        size = Size(box.width, box.height),
                                        cornerRadius = corner
                                    )
                                }
                            }
                        }
                        .semantics {
                            readHighlightedWords = semanticReadWords
                            currentHighlightedWord = semanticCurrentWord
                        }
                        .pointerInput(prepared, paragraphSentences, currentSentence, isArabicParagraph) {
                            detectTapGestures { pos ->
                                onSelectParagraph(paragraphIndex)
                                val layout = paragraphTextLayout ?: return@detectTapGestures
                                val offset = layout.getOffsetForPosition(pos)
                                val word = prepared.annotatedString.getStringAnnotations("WORD", offset, offset).firstOrNull()
                                val sentenceTag = prepared.annotatedString.getStringAnnotations("SENTENCE", offset, offset).firstOrNull()
                                val sentence = paragraphSentences.firstOrNull {
                                    it.id.toString() == sentenceTag?.item
                                }
                                if (sentence != null) {
                                    if (word != null && !isArabicParagraph) {
                                        onWordTapped(word.item, sentence)
                                    } else {
                                        onPlayFromSentence(sentence)
                                    }
                                } else if (currentSentence != null) {
                                    onPlayFromSentence(currentSentence)
                                }
                            }
                        }
                        .testTag("reader_paragraph_text_$paragraphIndex")
                )
            }

            if (showParagraphTranslation) {
                Spacer(Modifier.height(14.dp))
                ParagraphTranslationSection(
                    paragraphIndex = paragraphIndex,
                    paragraphSentences = paragraphSentences,
                    isParagraphTranslating = isParagraphTranslating,
                    cachedParagraphTranslation = cachedParagraphTranslation,
                    translationFontSp = translationFontSp,
                    onSaveParagraphVocab = onSaveParagraphVocab,
                    onSaveSentenceVocab = onSaveSentenceVocab
                )
            }
        }
    }

    val positionedModifier = modifier.onGloballyPositioned { itemRootCoords = it }

    when (presentationMode) {
        ParagraphPresentationMode.CURRENT_CARD -> {
            AtelierCard(
                containerColor = if (isActiveParagraph) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)
                },
                borderColor = if (isActiveParagraph) {
                    atelier.activeParagraphStripe.copy(alpha = 0.45f)
                } else {
                    atelier.cardBorder
                },
                elevation = if (isActiveParagraph) 1.dp else 0.dp,
                shape = RoundedCornerShape(20.dp),
                modifier = positionedModifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                    if (isActiveParagraph) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(atelier.activeParagraphStripe)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        innerBody()
                    }
                }
            }
        }

        ParagraphPresentationMode.FLAT_A -> {
            Column(
                modifier = positionedModifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
            ) {
                innerBody()
                if (!isLastParagraph) {
                    Spacer(Modifier.height(20.dp))
                    HorizontalDivider(
                        thickness = 0.8.dp,
                        color = atelier.readerDivider.copy(alpha = 0.6f)
                    )
                }
            }
        }

        ParagraphPresentationMode.ACTIVE_HIGHLIGHT_B -> {
            val targetBg = when {
                isActiveParagraph -> atelier.readerActiveParagraphBg
                isSelectedParagraph -> atelier.readerSelectedParagraphBg
                else -> Color.Transparent
            }
            val animatedBg by animateColorAsState(
                targetValue = targetBg,
                animationSpec = tween(durationMillis = 220),
                label = "active_paragraph_bg"
            )
            val isHighlighted = isActiveParagraph || isSelectedParagraph
            Surface(
                color = animatedBg,
                shape = RoundedCornerShape(20.dp),
                modifier = positionedModifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
            ) {
                Box(
                    modifier = Modifier.padding(
                        horizontal = 12.dp,
                        vertical = if (isHighlighted) 10.dp else 2.dp
                    )
                ) {
                    innerBody()
                }
            }
        }
    }
}

@Composable
internal fun ParagraphTranslateIconButton(
    isTranslating: Boolean,
    hasTranslation: Boolean,
    isTranslationVisible: Boolean,
    autoInlineEnabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val atelier = LocalEcouteAtelierColors.current
    val enabled = !isTranslating && !(autoInlineEnabled && hasTranslation)
    val contentDesc = when {
        isTranslating -> stringResource(R.string.reader_paragraph_translating)
        hasTranslation && autoInlineEnabled -> stringResource(R.string.reader_translation_complete)
        hasTranslation && isTranslationVisible -> stringResource(R.string.reader_hide_translation)
        hasTranslation -> stringResource(R.string.reader_show_translation)
        else -> stringResource(R.string.reader_translate_paragraph)
    }

    val isShownState = hasTranslation && isTranslationVisible
    val bgColor = when {
        isShownState -> atelier.readerSageAccent.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val borderStroke = if (isShownState) {
        Modifier.border(
            width = 1.dp,
            color = atelier.readerSageAccent.copy(alpha = 0.35f),
            shape = RoundedCornerShape(12.dp)
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .then(borderStroke)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = contentDesc
            },
        contentAlignment = Alignment.Center
    ) {
        when {
            isTranslating -> CircularProgressIndicator(
                modifier = Modifier.size(19.dp),
                strokeWidth = 2.dp,
                color = atelier.readerSageAccent
            )
            hasTranslation && autoInlineEnabled -> Icon(
                imageVector = Icons.Rounded.CheckCircleOutline,
                contentDescription = null,
                tint = atelier.readerSageAccent,
                modifier = Modifier.size(22.dp)
            )
            isShownState -> Icon(
                imageVector = Icons.Rounded.VisibilityOff,
                contentDescription = null,
                tint = atelier.readerSageAccent,
                modifier = Modifier.size(22.dp)
            )
            else -> {
                Icon(
                    imageVector = Icons.Rounded.Translate,
                    contentDescription = null,
                    tint = if (hasTranslation) atelier.readerSageAccent else atelier.readerMetaText,
                    modifier = Modifier.size(22.dp)
                )
                if (hasTranslation) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(atelier.readerSageAccent)
                    )
                }
            }
        }
    }
}

@Composable
private fun ParagraphTranslationSection(
    paragraphIndex: Int,
    paragraphSentences: List<Sentence>,
    isParagraphTranslating: Boolean,
    cachedParagraphTranslation: String?,
    translationFontSp: Float,
    onSaveParagraphVocab: (List<Sentence>, String) -> Unit,
    onSaveSentenceVocab: (Sentence, String) -> Unit
) {
    val atelier = LocalEcouteAtelierColors.current
    val resolvedTranslation = cachedParagraphTranslation?.takeIf(String::isNotBlank)
        ?: paragraphSentences.mapNotNull { it.cachedArabicTranslation?.takeIf(String::isNotBlank) }
            .joinToString("\n")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(1.dp))
                .background(atelier.readerSageAccent.copy(alpha = 0.45f))
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            when {
                isParagraphTranslating -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = atelier.readerSageAccent
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.reader_translating_paragraph_locally),
                            style = MaterialTheme.typography.bodySmall,
                            color = atelier.readerMetaText
                        )
                    }
                }
                resolvedTranslation.isNotBlank() -> {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        Text(
                            text = resolvedTranslation,
                            style = TextStyle(
                                fontFamily = ArabicSansFamily,
                                fontWeight = FontWeight.Normal,
                                fontSize = translationFontSp.sp,
                                lineHeight = (translationFontSp * 1.7f).sp,
                                color = atelier.readerTranslationText,
                                textAlign = TextAlign.Start
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    val hasAnySentenceCached = paragraphSentences.any { !it.cachedArabicTranslation.isNullOrBlank() }
                    if (!cachedParagraphTranslation.isNullOrBlank() || hasAnySentenceCached) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!cachedParagraphTranslation.isNullOrBlank()) {
                                TextButton(
                                    onClick = {
                                        onSaveParagraphVocab(paragraphSentences, cachedParagraphTranslation)
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("save_paragraph_$paragraphIndex")
                                ) {
                                    Icon(
                                        Icons.Rounded.BookmarkAdd,
                                        contentDescription = stringResource(R.string.reader_save_paragraph_content_description),
                                        tint = atelier.readerSageAccent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        stringResource(R.string.reader_save_paragraph_to_vocabulary),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = atelier.readerSageAccent
                                    )
                                }
                            } else {
                                Spacer(Modifier.width(1.dp))
                            }
                            Row(horizontalArrangement = Arrangement.End) {
                                paragraphSentences.forEach { sentence ->
                                    val translated = sentence.cachedArabicTranslation
                                    if (!translated.isNullOrBlank()) {
                                        IconButton(
                                            onClick = { onSaveSentenceVocab(sentence, translated) },
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("save_sentence_${sentence.sentenceIndex}")
                                        ) {
                                            Icon(
                                                Icons.Rounded.BookmarkAdd,
                                                contentDescription = stringResource(
                                                    R.string.reader_save_sentence_translation_content_description
                                                ),
                                                tint = atelier.readerMetaText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    Text(
                        text = stringResource(R.string.reader_translate_paragraph_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = atelier.readerMetaText
                    )
                }
            }
        }
    }
}

private val paragraphWordRegex = Regex("""[\p{L}\p{N}]+(?:['’\-][\p{L}\p{N}]+)*""")

internal fun buildPreparedParagraphText(sentences: List<Sentence>): PreparedParagraphText {
    val sentenceSpans = ArrayList<ParagraphSentenceSpan>(sentences.size)
    val wordSpans = ArrayList<ParagraphWordSpan>()
    val annotated = buildAnnotatedString {
        var paragraphOffset = 0
        sentences.forEachIndexed { index, sentence ->
            val sentenceStart = paragraphOffset
            append(sentence.originalText)
            val sentenceEnd = sentenceStart + sentence.originalText.length
            if (sentenceEnd > sentenceStart) {
                addStringAnnotation("SENTENCE", sentence.id.toString(), sentenceStart, sentenceEnd)
                sentenceSpans.add(
                    ParagraphSentenceSpan(
                        sentenceIndex = sentence.sentenceIndex,
                        sentenceId = sentence.id,
                        startInParagraph = sentenceStart,
                        endInParagraph = sentenceEnd
                    )
                )
            }
            paragraphWordRegex.findAll(sentence.originalText).forEach { match ->
                val wordStartInSentence = match.range.first
                val wordEndInSentence = match.range.last + 1
                val pStart = sentenceStart + wordStartInSentence
                val pEnd = sentenceStart + wordEndInSentence
                addStringAnnotation("WORD", match.value, pStart, pEnd)
                wordSpans.add(
                    ParagraphWordSpan(
                        word = match.value,
                        sentenceIndex = sentence.sentenceIndex,
                        startInParagraph = pStart,
                        endInParagraph = pEnd,
                        startInSentence = wordStartInSentence,
                        endInSentence = wordEndInSentence
                    )
                )
            }
            paragraphOffset = sentenceEnd
            if (index < sentences.lastIndex) {
                append(" ")
                paragraphOffset++
            }
        }
    }
    return PreparedParagraphText(
        annotatedString = annotated,
        sentences = sentenceSpans,
        words = wordSpans
    )
}

internal fun resolveParagraphWordHighlightStates(
    prepared: PreparedParagraphText,
    tracking: ReadingTrackingState,
    isTrackingThisChapter: Boolean
): List<WordHighlightVisualState> {
    if (!isTrackingThisChapter ||
        prepared.words.isEmpty() ||
        tracking.sessionStartSentenceIndex < 0 ||
        tracking.activeSentenceIndex < 0
    ) {
        return emptyList()
    }

    val activeSentence = tracking.activeSentenceIndex
    val sessionStart = tracking.sessionStartSentenceIndex
    val hasActiveWord = tracking.activeWordStartChar >= 0 &&
        tracking.activeWordEndChar > tracking.activeWordStartChar
    val reachedEnd = tracking.reachedWordEndCharInSentence.coerceAtLeast(0)

    return prepared.words.map { span ->
        when {
            span.sentenceIndex < sessionStart -> WordHighlightVisualState.UNREAD
            span.sentenceIndex < activeSentence -> WordHighlightVisualState.READ
            span.sentenceIndex == activeSentence -> {
                val overlapsCurrent = hasActiveWord &&
                    span.endInSentence > tracking.activeWordStartChar &&
                    span.startInSentence < tracking.activeWordEndChar
                when {
                    overlapsCurrent -> WordHighlightVisualState.CURRENT
                    (hasActiveWord && span.endInSentence <= tracking.activeWordStartChar) ||
                        span.endInSentence <= reachedEnd -> WordHighlightVisualState.READ
                    else -> WordHighlightVisualState.UNREAD
                }
            }
            else -> WordHighlightVisualState.UNREAD
        }
    }
}

/**
 * Computes tight per-line glyph bounding boxes strictly inside [startInParagraph, endInParagraph)
 * without extending beyond word width or into inter-line leading whitespace.
 */
internal fun computeWordHighlightBoxes(
    layout: TextLayoutResult,
    startInParagraph: Int,
    endInParagraph: Int,
    fontSizePx: Float
): List<Rect> {
    val textLen = layout.layoutInput.text.length
    if (textLen <= 0 || startInParagraph < 0 || endInParagraph <= startInParagraph) return emptyList()
    val safeStart = startInParagraph.coerceIn(0, textLen - 1)
    val safeEnd = endInParagraph.coerceIn(safeStart + 1, textLen)

    val firstLine = layout.getLineForOffset(safeStart)
    val lastLine = layout.getLineForOffset((safeEnd - 1).coerceAtLeast(safeStart))
    val maxWidth = layout.size.width.toFloat().coerceAtLeast(0f)
    val results = ArrayList<Rect>((lastLine - firstLine + 1).coerceAtLeast(1))

    for (line in firstLine..lastLine) {
        val lineStart = layout.getLineStart(line)
        val lineEnd = layout.getLineEnd(line, visibleEnd = true)
        val segStart = maxOf(safeStart, lineStart)
        val segEnd = minOf(safeEnd, lineEnd)
        if (segEnd <= segStart) continue

        var minLeft = Float.POSITIVE_INFINITY
        var maxRight = Float.NEGATIVE_INFINITY
        for (charIdx in segStart until segEnd) {
            val charBox = layout.getBoundingBox(charIdx)
            if (charBox.left < minLeft) minLeft = charBox.left
            if (charBox.right > maxRight) maxRight = charBox.right
        }
        if (!minLeft.isFinite() || !maxRight.isFinite()) continue

        val clampedLeft = minLeft.coerceIn(0f, maxWidth)
        val clampedRight = maxRight.coerceIn(clampedLeft, maxWidth)
        if (clampedRight <= clampedLeft) continue

        val lineTop = layout.getLineTop(line)
        val lineBottom = layout.getLineBottom(line)
        val baseline = layout.getLineBaseline(line)
        val inkTop = (baseline - fontSizePx * 0.90f).coerceIn(lineTop, lineBottom)
        val inkBottom = (baseline + fontSizePx * 0.24f).coerceIn(inkTop + 1f, lineBottom)
        if (inkBottom <= inkTop) continue

        results.add(
            Rect(
                left = clampedLeft,
                top = inkTop,
                right = clampedRight,
                bottom = inkBottom
            )
        )
    }
    return results
}
