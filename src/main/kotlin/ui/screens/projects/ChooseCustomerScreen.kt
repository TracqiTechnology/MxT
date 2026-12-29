package ui.screens.projects

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import data.project.Customer
import data.project.isUnfiled
import di.rememberAppProjectRepository
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import ui.components.LocalFileChooser
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqChip
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqSearchField
import ui.components.tq.TqTableRowDivider
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import ui.theme.TqTheme
import java.io.File

/** True when [query] (case-insensitive) is in the customer's name, one of their car names, files, part numbers or VINs. */
internal fun customerMatches(customer: Customer, cars: List<Car>, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    fun hit(text: String?) = text != null && text.contains(q, ignoreCase = true)
    return hit(customer.name) || cars.any { car ->
        hit(car.name) || hit(car.partNumber) || hit(car.vin) ||
            listOf(car.workingBin, car.definitions.xdf, car.definitions.kp, car.definitions.a2l, car.definitions.winOlsCsv)
                .any { it != null && hit(File(it).name) }
    }
}

private enum class QuickBadgeIcon { CHIP, LOG_CHART, INBOX }

/** Who are you working with? A centred column: optional back link (#277), search, customers, "Add customer", and quick starts. */
@Composable
fun ChooseCustomerScreen(navState: NavigationState) {
    val c = projectColors()
    val projectRepo = rememberAppProjectRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val allCustomers by projectRepo.customers.collectAsState()
    // Unfiled is a reserved record: it has its own row below, never a place in the customer list.
    val customers = allCustomers.filter { !it.isUnfiled }
    val cars by projectRepo.cars.collectAsState()
    val openCar by projectRepo.openCar.collectAsState()
    val unfiledCars = cars.filter { it.isUnfiled }
    val quickStart = LocalQuickStart.current
    val chooser = LocalFileChooser.current
    val unreadable by projectRepo.unreadableCars.collectAsState()
    val migrationError by projectRepo.migrationError.collectAsState()
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }

    val shown = customers.filter { customerMatches(it, cars.filter { car -> car.customerId == it.id }, query) }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            openCar?.let { activeCar ->
                TqQuietLink(
                    text = "← ${activeCar.name}",
                    onClick = { if (!navState.back()) navState.navigateToCar() },
                    modifier = Modifier.testTag("customer-back-to-car"),
                )
            }

            val wordmarkRes = if (TqTheme.colors.isDark) "brand/mxt-wordmark.svg" else "brand/mxt-wordmark-light.svg"
            @Suppress("DEPRECATION")
            Image(
                painter = painterResource(wordmarkRes),
                contentDescription = "MxT",
                contentScale = ContentScale.Fit,
                modifier = Modifier.height(30.dp),
            )
            Text("Who are you working with?", style = ProjectType.h1(), color = c.text)

            TqSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "Name, car or VIN",
                modifier = Modifier.fillMaxWidth().testTag("customer-search"),
            )

            Plate(Modifier.fillMaxWidth().testTag("customer-list"), contentPadding = PaddingValues(0.dp)) {
                Column {
                    if (shown.isEmpty()) {
                        Text(
                            text = if (customers.isEmpty()) "No customers yet." else "No customer matches “${query.trim()}”",
                            style = ProjectType.body(), color = c.text2,
                            modifier = Modifier.padding(20.dp).testTag("customer-empty"),
                        )
                    }
                    shown.forEachIndexed { index, customer ->
                        if (index > 0) TqTableRowDivider()
                        CustomerRow(customer, cars.filter { it.customerId == customer.id }) {
                            val open = {
                                projectRepo.openCustomer(customer.id)
                                navState.navigateToCustomerHome()
                            }
                            // The customer already open keeps its car (and a recording on it): nothing to ask (#248).
                            if (projectRepo.openCustomer.value?.id == customer.id) open()
                            else recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH, open)
                        }
                    }
                }
            }

            TqOutlineButton(
                "Add customer",
                onClick = { adding = true },
                size = TqButtonSize.LARGE,
                modifier = Modifier.testTag("add-customer"),
            )

            Kicker("Without a customer", Modifier.padding(top = 8.dp))
            Plate(Modifier.fillMaxWidth().testTag("without-customer"), contentPadding = PaddingValues(0.dp)) {
                Column {
                    QuickRow(
                        tag = "quick-open-bin",
                        icon = QuickBadgeIcon.CHIP,
                        title = "Open a BIN",
                        subtitle = "Starts a car with no customer. File it later.",
                        showChevron = true,
                    ) { quickStart?.pickBin(chooser) }
                    TqTableRowDivider()
                    QuickRow(
                        tag = "quick-open-log",
                        icon = QuickBadgeIcon.LOG_CHART,
                        title = "Open a log",
                        subtitle = "Opens in the Plotter as a car with no BIN. Add the BIN later.",
                        showChevron = true,
                    ) { quickStart?.pickLog(chooser) }
                    TqTableRowDivider()
                    QuickRow(
                        tag = "quick-unfiled",
                        icon = QuickBadgeIcon.INBOX,
                        title = "Unfiled",
                        subtitle = unfiledSummary(unfiledCars),
                        chips = familyOrder.filter { f -> unfiledCars.any { it.family == f } },
                        showChevron = false,
                    ) {
                        val open = {
                            projectRepo.openUnfiled()
                            navState.navigateToCustomerHome()
                        }
                        if (projectRepo.openCustomer.value?.isUnfiled == true) open()
                        else recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH, open)
                    }
                }
            }
            Text(
                "Or drop a BIN or a log anywhere on this window.",
                style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("quick-drop-hint"),
            )

            migrationError?.let { Text(it, style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("migration-error")) }
            unreadable.forEach {
                Text(
                    "Can’t read this car (${it.reason}): ${it.directoryName}",
                    style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("unreadable-car"),
                )
            }
        }
    }

    if (adding) AddCustomerDialog(onDismiss = { adding = false }) { name, email ->
        val customer = projectRepo.addCustomer(name, email)
        adding = false
        recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH) {
            projectRepo.openCustomer(customer.id)
            navState.navigateToCustomerHome()
        }
    }
}

/** "2 cars · A and B", "5 cars · A, B and 3 more", or "No cars yet". */
internal fun unfiledSummary(cars: List<Car>): String = when {
    cars.isEmpty() -> "No cars yet"
    else -> {
        val count = if (cars.size == 1) "1 car" else "${cars.size} cars"
        val names = cars.take(2).joinToString(", ") { it.name }
        val more = cars.size - 2
        "$count · " + if (more > 0) "$names and $more more" else names
    }
}

@Composable
private fun QuickRowBadge(icon: QuickBadgeIcon, tag: String) {
    val tq = TqTheme.colors
    val strokeColor = tq.text2
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(tq.ink.copy(alpha = 0.06f))
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val s = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val w = size.width
            val h = size.height
            when (icon) {
                QuickBadgeIcon.CHIP -> {
                    val inset = w * 0.22f
                    val body = w - inset * 2f
                    drawRoundRect(
                        color = strokeColor,
                        topLeft = Offset(inset, inset),
                        size = Size(body, body),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                        style = s,
                    )
                    val inner = w * 0.38f
                    drawRect(
                        color = strokeColor,
                        topLeft = Offset(inner, inner),
                        size = Size(w - inner * 2f, h - inner * 2f),
                        style = s,
                    )
                    val pinPositions = listOf(0.36f, 0.64f)
                    for (p in pinPositions) {
                        drawLine(strokeColor, Offset(w * p, 0f), Offset(w * p, inset), strokeWidth = s.width, cap = StrokeCap.Round)
                        drawLine(strokeColor, Offset(w * p, h - inset), Offset(w * p, h), strokeWidth = s.width, cap = StrokeCap.Round)
                        drawLine(strokeColor, Offset(0f, h * p), Offset(inset, h * p), strokeWidth = s.width, cap = StrokeCap.Round)
                        drawLine(strokeColor, Offset(w - inset, h * p), Offset(w, h * p), strokeWidth = s.width, cap = StrokeCap.Round)
                    }
                }
                QuickBadgeIcon.LOG_CHART -> {
                    drawLine(strokeColor, Offset(w * 0.08f, h * 0.86f), Offset(w * 0.92f, h * 0.86f), strokeWidth = s.width, cap = StrokeCap.Round)
                    val path = Path().apply {
                        moveTo(w * 0.12f, h * 0.68f)
                        lineTo(w * 0.36f, h * 0.42f)
                        lineTo(w * 0.58f, h * 0.56f)
                        lineTo(w * 0.88f, h * 0.22f)
                    }
                    drawPath(path, color = strokeColor, style = s)
                }
                QuickBadgeIcon.INBOX -> {
                    val tray = Path().apply {
                        moveTo(w * 0.16f, h * 0.22f)
                        lineTo(w * 0.84f, h * 0.22f)
                        lineTo(w * 0.92f, h * 0.58f)
                        lineTo(w * 0.92f, h * 0.82f)
                        lineTo(w * 0.08f, h * 0.82f)
                        lineTo(w * 0.08f, h * 0.58f)
                        close()
                    }
                    drawPath(tray, color = strokeColor, style = s)
                    val notch = Path().apply {
                        moveTo(w * 0.08f, h * 0.58f)
                        lineTo(w * 0.34f, h * 0.58f)
                        lineTo(w * 0.42f, h * 0.70f)
                        lineTo(w * 0.58f, h * 0.70f)
                        lineTo(w * 0.66f, h * 0.58f)
                        lineTo(w * 0.92f, h * 0.58f)
                    }
                    drawPath(notch, color = strokeColor, style = s)
                }
            }
        }
    }
}

@Composable
private fun QuickRow(
    tag: String,
    icon: QuickBadgeIcon,
    title: String,
    subtitle: String,
    chips: List<data.model.EcuPlatform> = emptyList(),
    showChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val c = projectColors()
    Row(
        modifier = Modifier.fillMaxWidth().height(68.dp).clickable(onClick = onClick)
            .padding(horizontal = 16.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        QuickRowBadge(icon, "$tag-icon")
        Column(Modifier.weight(1f)) {
            Text(
                title, style = ProjectType.body().copy(fontWeight = FontWeight.SemiBold),
                color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle, style = ProjectType.small(), color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("$tag-sub"),
            )
        }
        if (chips.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (family in chips) TqChip(family.shortName, ChipKind.Neutral, small = true)
            }
        }
        if (showChevron) {
            Text(
                text = "›",
                style = TqTheme.typography.titleMedium.copy(fontSize = 18.sp),
                color = c.text3,
                modifier = Modifier.testTag("$tag-chevron"),
            )
        }
    }
}

@Composable
private fun CustomerRow(customer: Customer, cars: List<Car>, onClick: () -> Unit) {
    val c = projectColors()
    Row(
        modifier = Modifier.fillMaxWidth().height(72.dp).clickable(onClick = onClick)
            .padding(horizontal = 16.dp).testTag("customer-row-${customer.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Avatar(customer.name, size = 40)
        Column(Modifier.weight(1f)) {
            Text(
                customer.name, style = ProjectType.body().copy(fontWeight = FontWeight.SemiBold),
                color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("customer-name-${customer.id}"),
            )
            Text(
                if (cars.isEmpty()) "No cars yet" else cars.joinToString(" · ") { it.name },
                style = ProjectType.small(), color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("customer-cars-${customer.id}"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag("customer-chips-${customer.id}")) {
            for (family in familyOrder.filter { f -> cars.any { it.family == f } }) TqChip(family.shortName, ChipKind.Neutral, small = true)
        }
    }
}

@Composable
internal fun AddCustomerDialog(onDismiss: () -> Unit, onAdd: (name: String, email: String?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add customer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TqPillField(name, { name = it }, Modifier.fillMaxWidth().testTag("add-customer-name"), placeholder = "Name")
                TqPillField(email, { email = it }, Modifier.fillMaxWidth().testTag("add-customer-email"), placeholder = "Email (optional)")
            }
        },
        confirmButton = {
            TqPrimaryButton(
                "Add",
                onClick = { onAdd(name, email.ifBlank { null }) },
                enabled = name.isNotBlank(),
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("add-customer-confirm"),
            )
        },
        dismissButton = {
            TqOutlineButton("Cancel", onClick = onDismiss, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("add-customer-cancel"))
        },
    )
}
