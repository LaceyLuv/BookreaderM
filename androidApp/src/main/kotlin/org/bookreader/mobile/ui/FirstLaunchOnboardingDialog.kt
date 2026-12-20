package org.bookreader.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.bookreader.mobile.settings.ReaderSettingsGesture
import org.bookreader.mobile.settings.TxtReadingMode

data class OnboardingActions(
    val selectMode: (TxtReadingMode) -> Unit = {},
    val selectGesture: (ReaderSettingsGesture) -> Unit = {},
    val next: () -> Unit = {},
    val back: () -> Unit = {},
    val complete: () -> Unit = {},
    val updateMode: (TxtReadingMode) -> Unit = {},
    val updateGesture: (ReaderSettingsGesture) -> Unit = {},
    val retry: () -> Unit = {},
)

@Composable
internal fun FirstLaunchOnboardingDialog(state: OnboardingUiState, actions: OnboardingActions) {
    val first = state.step == OnboardingStep.READING_MODE
    val enabled = !state.saving
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
    ) {
        BackHandler(enabled = !first && enabled, onBack = actions.back)
        Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.testTag("onboarding_dialog")) {
            key(state.step) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(if (first) "독서 기본 설정 · 1/2" else "독서 기본 설정 · 2/2",
                        style = MaterialTheme.typography.labelLarge)
                    Text(if (first) "어떤 방식으로 읽는 게 편하세요?" else "읽는 중에 설정을 어떻게 열까요?",
                        style = MaterialTheme.typography.titleLarge)
                    if (first) {
                        ReadingModeOptions("onboarding", state.readingMode, enabled, actions.selectMode)
                    } else {
                        GestureOptions("onboarding", state.settingsGesture, enabled, actions.selectGesture)
                    }
                    state.error?.let { message ->
                        Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                            Text(message, Modifier.fillMaxWidth().padding(12.dp))
                        }
                    }
                    Text("나중에 앱 설정에서 바꿀 수 있어요.", style = MaterialTheme.typography.bodySmall)
                    if (!first) {
                        OutlinedButton(onClick = actions.back, enabled = enabled,
                            modifier = Modifier.fillMaxWidth().testTag("onboarding_back")) { Text("이전") }
                    }
                    Button(
                        onClick = if (first) actions.next else actions.complete,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth().testTag(if (first) "onboarding_next" else "onboarding_complete"),
                    ) {
                        Text(when {
                            state.saving -> "저장 중…"
                            first -> "다음"
                            state.error != null -> "다시 시도"
                            else -> "완료"
                        })
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReadingModeOptions(prefix: String, mode: TxtReadingMode, enabled: Boolean, select: (TxtReadingMode) -> Unit) {
    Column(Modifier.selectableGroup()) {
        TxtReadingMode.entries.forEach { option ->
            ChoiceRow(
                tag = "${prefix}_reading_mode_${option.name}",
                label = if (option == TxtReadingMode.PAGES) "페이지 방식" else "스크롤 방식",
                description = if (option == TxtReadingMode.PAGES) {
                    "좌우 탭·스와이프로 한 쪽씩 넘겨 읽기"
                } else {
                    "위아래로 부드럽게 이어서 읽기"
                },
                selected = option == mode,
                enabled = enabled,
            ) { select(option) }
        }
    }
}

@Composable
internal fun GestureOptions(prefix: String, gesture: ReaderSettingsGesture, enabled: Boolean, select: (ReaderSettingsGesture) -> Unit) {
    Column(Modifier.selectableGroup()) {
        ReaderSettingsGesture.entries.forEach { option ->
            ChoiceRow(
                tag = "${prefix}_gesture_${option.name}",
                label = if (option == ReaderSettingsGesture.DOUBLE_TAP) "화면 더블탭" else "여백 길게 누르기",
                description = if (option == ReaderSettingsGesture.DOUBLE_TAP) {
                    "읽는 화면을 두 번 빠르게 탭해 설정 열기"
                } else {
                    "본문 바깥 여백을 길게 눌러 설정 열기"
                },
                selected = option == gesture,
                enabled = enabled,
            ) { select(option) }
        }
    }
    Text(
        text = "TXT와 EPUB에서 본문을 길게 누르면 텍스트를 선택할 수 있어요. 길게 눌러 설정을 열 때는 여백을 눌러 주세요. 만화는 더블탭으로 확대합니다.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChoiceRow(
    tag: String,
    label: String,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    choose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = choose)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
