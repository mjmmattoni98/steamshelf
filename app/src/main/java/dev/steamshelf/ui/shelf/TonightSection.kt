package dev.steamshelf.ui.shelf

import dev.steamshelf.shelf.LogStep
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.media.Stage
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.TonightPlan
import dev.steamshelf.shelf.TonightPlanner
import dev.steamshelf.shelf.TonightTime
import dev.steamshelf.shelf.TonightWhat
import dev.steamshelf.shelf.TonightWhere
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/** The three answers of “Tonight I have [time] to [what] on [where]”. */
data class Tonight(
    val time: TonightTime = TonightTime.TWO_HOURS,
    val what: TonightWhat = TonightWhat.ANYTHING,
    val where: TonightWhere = TonightWhere.ANYWHERE,
)

data class TonightState(
    val loaded: Boolean = false,
    val plans: List<TonightPlan> = emptyList(),
    /** In-progress titles, most recently touched first. */
    val continuing: List<ShelfItem> = emptyList(),
)

/** Home's own part: the Tonight picker and “Pick up where you left off”, both read from the shared index. */
class TonightViewModel(
    source: ShelfSource,
    private val savedState: SavedStateHandle,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _tonight = MutableStateFlow(
        Tonight(
            time = savedState.get<String>(KEY_TIME)?.let { n -> TonightTime.entries.find { it.name == n } } ?: TonightTime.TWO_HOURS,
            what = savedState.get<String>(KEY_WHAT)?.let { n -> TonightWhat.entries.find { it.name == n } } ?: TonightWhat.ANYTHING,
            where = savedState.get<String>(KEY_WHERE)?.let { n -> TonightWhere.entries.find { it.name == n } } ?: TonightWhere.ANYWHERE,
        ),
    )
    val tonight: StateFlow<Tonight> = _tonight.asStateFlow()

    val state: StateFlow<TonightState> = combine(source.index.filterNotNull(), _tonight) { index, tonight ->
        build(index, tonight, clock())
    }.conflate().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TonightState())

    fun set(tonight: Tonight) {
        _tonight.value = tonight
        savedState[KEY_TIME] = tonight.time.name
        savedState[KEY_WHAT] = tonight.what.name
        savedState[KEY_WHERE] = tonight.where.name
    }

    fun libraryFilter() = _tonight.value.let { TonightPlanner.filterFor(it.what, it.where) }

    companion object {
        private const val KEY_TIME = "tonight_time"
        private const val KEY_WHAT = "tonight_what"
        private const val KEY_WHERE = "tonight_where"
        private const val CONTINUE_COUNT = 12

        internal fun build(index: ShelfIndex, tonight: Tonight, now: Long) = TonightState(
            loaded = true,
            plans = TonightPlanner.plan(index, tonight.time, tonight.what, tonight.where, now),
            continuing = index.items.asSequence()
                .filter { it.stage == Stage.ACTIVE && !it.hidden }
                .sortedByDescending { it.lastActivity }
                .take(CONTINUE_COUNT)
                .toList(),
        )
    }
}

/** Home's top rows, placed above the recommendations. */
fun LazyListScope.tonightSection(
    tonight: Tonight,
    state: TonightState,
    onChange: (Tonight) -> Unit,
    onOpenTitle: (String) -> Unit,
    onOpenInLibrary: () -> Unit,
    onLog: (ShelfItem, LogStep) -> Unit,
) {
    item(key = "tonight-picker") { TonightPicker(tonight, onChange) }
    item(key = "tonight-head") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (state.plans.isEmpty()) stringResource(R.string.tonight_nothing_fits)
                    else pluralStringResource(R.plurals.tonight_fits, state.plans.size, state.plans.size),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    stringResource(if (state.plans.isEmpty()) R.string.tonight_try_more else R.string.tonight_order_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onOpenInLibrary) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                Text(stringResource(R.string.tonight_open_in_library), Modifier.padding(start = 6.dp))
            }
        }
    }
    if (state.plans.isNotEmpty()) {
        item(key = "tonight-plans") {
            val budget = if (tonight.time.limited) tonight.time.minutes else state.plans.maxOf { it.minutes }.coerceAtLeast(1)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.plans, key = { it.item.key }) { plan ->
                    PlanCard(plan, budget, onClick = { onOpenTitle(plan.item.key) }, modifier = Modifier.width(300.dp), onLog = onLog)
                }
            }
        }
    }
    if (state.continuing.isNotEmpty()) {
        item(key = "continue-head") {
            Text(
                stringResource(R.string.home_continue),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }
        item(key = "continue-row") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.continuing, key = { it.key }) { item ->
                    Column(Modifier.width(168.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ShelfCard(item, onClick = { onOpenTitle(item.key) })
                        QuickLog(item, onLog)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TonightPicker(tonight: Tonight, onChange: (Tonight) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.tonight_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        PickerRow(stringResource(R.string.tonight_label_time)) {
            TonightTime.entries.forEach { time ->
                Choice(stringResource(time.labelRes()), tonight.time == time) { onChange(tonight.copy(time = time)) }
            }
        }
        PickerRow(stringResource(R.string.tonight_label_what)) {
            TonightWhat.entries.forEach { what ->
                Choice(stringResource(what.labelRes()), tonight.what == what) { onChange(tonight.copy(what = what)) }
            }
        }
        PickerRow(stringResource(R.string.tonight_label_where)) {
            TonightWhere.entries.forEach { where ->
                Choice(stringResource(where.labelRes()), tonight.where == where) { onChange(tonight.copy(where = where)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerRow(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

private fun TonightTime.labelRes(): Int = when (this) {
    TonightTime.HALF_HOUR -> R.string.tonight_time_30m
    TonightTime.HOUR -> R.string.tonight_time_1h
    TonightTime.TWO_HOURS -> R.string.tonight_time_2h
    TonightTime.EVENING -> R.string.tonight_time_evening
    TonightTime.ANY -> R.string.tonight_time_any
}

private fun TonightWhat.labelRes(): Int = when (this) {
    TonightWhat.ANYTHING -> R.string.tonight_what_anything
    TonightWhat.PLAY -> R.string.tonight_what_play
    TonightWhat.WATCH -> R.string.tonight_what_watch
    TonightWhat.READ -> R.string.tonight_what_read
}

private fun TonightWhere.labelRes(): Int = when (this) {
    TonightWhere.ANYWHERE -> R.string.tonight_where_anywhere
    TonightWhere.STEAM_DECK -> R.string.tonight_where_deck
    TonightWhere.LINUX -> R.string.tonight_where_linux
}
