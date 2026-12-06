package ui.screens.projects

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.Car
import data.project.CurrentProject
import data.project.Customer
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import java.io.File

/** True when [query] (case-insensitive) is in the customer's name, one of their car names, files, part numbers or VINs. */
internal fun customerMatches(customer: Customer, cars: List<Car>, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    fun hit(text: String?) = text != null && text.contains(q, ignoreCase = true)
    return hit(customer.name) || cars.any { car ->
        hit(car.name) || hit(car.partNumber) || hit(car.vin) ||
            listOf(car.workingBin, car.definitions.xdf, car.definitions.kp, car.definitions.a2l)
                .any { it != null && hit(File(it).name) }
    }
}

/** Who are you working with? A centred column: search, the customers, "Add customer". */
@Composable
fun ChooseCustomerScreen(navState: NavigationState) {
    val c = projectColors()
    val store by CurrentProject.store.collectAsState()
    val customers by store.customers.collectAsState()
    val cars by store.cars.collectAsState()
    val unreadable by store.unreadableCars.collectAsState()
    val migrationError by CurrentProject.migrationError.collectAsState()
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }

    val shown = customers.filter { customerMatches(it, cars.filter { car -> car.customerId == it.id }, query) }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Image(
                    painter = painterResource("pistons_0.png"),
                    contentDescription = "TracQi Logo",
                    modifier = Modifier.size(30.dp),
                    colorFilter = ColorFilter.tint(c.primary),
                )
                Text("MxT", style = ProjectType.title(), color = c.primary)
            }
            Text("Who are you working with?", style = ProjectType.h1(), color = c.text)

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Name, car or VIN") },
                singleLine = true,
                shape = ProjectPillShape,
                modifier = Modifier.fillMaxWidth().testTag("customer-search"),
            )

            Plate(Modifier.fillMaxWidth().testTag("customer-list")) {
                Column {
                    if (shown.isEmpty()) {
                        Text(
                            text = if (customers.isEmpty()) "No customers yet." else "No customer matches “${query.trim()}”",
                            style = ProjectType.body(), color = c.text2,
                            modifier = Modifier.padding(20.dp).testTag("customer-empty"),
                        )
                    }
                    shown.forEachIndexed { index, customer ->
                        if (index > 0) HorizontalDivider(color = c.border)
                        CustomerRow(customer, cars.filter { it.customerId == customer.id }) {
                            CurrentProject.openCustomer(customer.id)
                            navState.navigateToCustomerHome()
                        }
                    }
                }
            }

            OutlinePillButton("Add customer", onClick = { adding = true }, modifier = Modifier.testTag("add-customer"))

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
        val customer = store.addCustomer(name, email)
        adding = false
        CurrentProject.openCustomer(customer.id)
        navState.navigateToCustomerHome()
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
            for (family in familyOrder.filter { f -> cars.any { it.family == f } }) FamilyChip(family)
        }
    }
}

@Composable
private fun AddCustomerDialog(onDismiss: () -> Unit, onAdd: (name: String, email: String?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add customer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    name, { name = it }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("add-customer-name"),
                )
                OutlinedTextField(
                    email, { email = it }, label = { Text("Email (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("add-customer-email"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onAdd(name, email.ifBlank { null }) },
                enabled = name.isNotBlank(),
                modifier = Modifier.testTag("add-customer-confirm"),
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("add-customer-cancel")) { Text("Cancel") } },
    )
}
