package io.github.frankgrobbelaar.tansu.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.ui.theme.KiriCorners
import kotlinx.coroutines.flow.drop

/**
 * A labelled one-line field: the label above, a hint below where one helps. A [secret] field hides
 * what's typed, with a button to show it. The text is [value], changed through [onValueChange], as
 * the screen's state holds it; the field keeps a [TextFieldState] of its own for typing and follows
 * [value] when something else changes it. An [inputTransformation] shapes what's typed.
 */
@Composable
fun TansuField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    placeholder: String? = null,
    secret: Boolean = false,
    inputTransformation: InputTransformation? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    /** Text after what's typed that can't be changed, such as a file's extension. */
    suffix: String = "",
) {
    var shown by rememberSaveable { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val state = rememberTextFieldState(value, onValueChange)
    val textStyle = typedTextStyle()
    val decorator =
        fieldDecorator(
            label,
            hint,
            placeholder,
            suffix,
            state.text.isEmpty(),
            focused,
            secret,
            shown,
        ) {
            shown = !shown
        }
    if (secret) {
        // Accessibility services get dots for a hidden secret, as from Android's own password
        // fields, rather than the secret itself.
        val dots = if (shown) null else AnnotatedString(DOT.repeat(state.text.length))
        BasicSecureTextField(
            state = state,
            modifier =
                modifier
                    .fillMaxWidth()
                    .then(
                        if (dots == null) Modifier else Modifier.semantics { editableText = dots }
                    ),
            inputTransformation = inputTransformation,
            textStyle = textStyle,
            keyboardOptions =
                keyboardOptions.copy(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
            interactionSource = interaction,
            cursorBrush = SolidColor(colors.primary),
            decorator = decorator,
            textObfuscationMode =
                if (shown) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
        )
    } else {
        BasicTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            inputTransformation = inputTransformation,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            lineLimits = TextFieldLineLimits.SingleLine,
            interactionSource = interaction,
            cursorBrush = SolidColor(colors.primary),
            decorator = decorator,
        )
    }
}

/**
 * A [TextFieldState] that tells [onValueChange] what's typed, and takes [value] when something else
 * changes it.
 */
@Composable
private fun rememberTextFieldState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val state = androidx.compose.foundation.text.input.rememberTextFieldState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.drop(1).collect { latestOnValueChange(it) }
    }
    LaunchedEffect(value) {
        if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
    }
    return state
}

@Composable
private fun typedTextStyle() =
    MaterialTheme.typography.bodyLarge.copy(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium,
    )

/** Puts the label, hint, placeholder, suffix and show button round the text. */
private fun fieldDecorator(
    label: String,
    hint: String?,
    placeholder: String?,
    suffix: String,
    empty: Boolean,
    focused: Boolean,
    secret: Boolean,
    shown: Boolean,
    onToggleShown: () -> Unit,
) = TextFieldDecorator { field ->
    val colors = MaterialTheme.colorScheme
    // The label and hint sit inside the field, so TalkBack reads them with it.
    FieldFrame(label = label, hint = hint, focused = focused, roomForButton = secret) {
        Box(modifier = Modifier.weight(1f)) {
            if (empty && placeholder != null) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurfaceVariant,
                )
            }
            field()
        }
        if (suffix.isNotEmpty()) {
            Text(
                text = suffix,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
            )
        }
        if (secret) ShowButton(shown = shown, onClick = onToggleShown)
    }
}

/** The label, the box the text sits in, and the hint. */
@Composable
private fun FieldFrame(
    label: String,
    hint: String?,
    focused: Boolean,
    roomForButton: Boolean,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
        )
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .height(48.dp)
                    .clip(KiriCorners.Field)
                    .background(colors.surfaceContainerLowest)
                    .border(
                        width = if (focused) 2.dp else 1.dp,
                        color = if (focused) colors.primary else colors.outlineVariant,
                        shape = KiriCorners.Field,
                    )
                    .padding(start = 14.dp, end = if (roomForButton) 2.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        if (hint != null) {
            Text(
                text = hint,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ShowButton(shown: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(
            imageVector = if (shown) TansuIcons.EyeOff else TansuIcons.Eye,
            contentDescription =
                stringResource(if (shown) R.string.hide_password else R.string.show_password),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** What a hidden secret's characters are to accessibility services, as Android's own show them. */
private const val DOT = "\u2022"
