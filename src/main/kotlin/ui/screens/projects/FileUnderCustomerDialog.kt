package ui.screens.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.Car
import data.project.isUnfiled
import di.rememberAppProjectRepository
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSearchField

/**
 * "File under a customer…": search the customers, pick one, or add one. Filing changes the car's customer and
 * nothing else about it. [onFiled] runs after the move.
 */
@Composable
fun FileUnderCustomerDialog(
    car: Car,
    onDismiss: () -> Unit,
    onFiled: (customerName: String) -> Unit = {},
    /** Runs the filing through [guard] (which calls its argument when it is safe to go on); null files at once. */
    guard: (((() -> Unit)) -> Unit)? = null,
) {
    val projectRepo = rememberAppProjectRepository()
    val c = projectColors()
    val customers by projectRepo.customers.collectAsState()
    val cars by projectRepo.cars.collectAsState()
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun file(customerId: String, name: String) {
        val move = {
            try {
                projectRepo.fileCarUnderCustomer(car.id, customerId)
                onFiled(name)
                onDismiss()
            } catch (e: Exception) {
                error = "Could not file ${car.name}: ${e.message}"
            }
        }
        if (guard == null) move() else guard(move)
    }

    val shown = customers.filter { !it.isUnfiled && customerMatches(it, cars.filter { car -> car.customerId == it.id }, query) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("File ${car.name} under a customer", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TqSearchField(query, { query = it }, placeholder = "Name, car or VIN", modifier = Modifier.fillMaxWidth().testTag("file-under-search"))
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                    if (shown.isEmpty()) {
                        Text(
                            if (customers.none { !it.isUnfiled }) "No customers yet." else "No customer matches “${query.trim()}”",
                            style = ProjectType.body(), color = c.text2, modifier = Modifier.padding(8.dp).testTag("file-under-empty"),
                        )
                    }
                    shown.forEach { customer ->
                        Row(
                            Modifier.fillMaxWidth().clickable { file(customer.id, customer.name) }.padding(horizontal = 8.dp, vertical = 10.dp)
                                .testTag("file-under-customer-${customer.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Avatar(customer.name, size = 28)
                            Text(customer.name, style = ProjectType.body(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                LinkText("Add customer", onClick = { adding = true }, modifier = Modifier.testTag("file-under-add-customer"))
                error?.let { Text(it, style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("file-under-error")) }
            }
        },
        confirmButton = {},
        dismissButton = { TqOutlineButton("Cancel", onClick = onDismiss, modifier = Modifier.testTag("file-under-cancel")) },
        modifier = Modifier.testTag("file-under-dialog"),
    )

    if (adding) AddCustomerDialog(onDismiss = { adding = false }) { name, email ->
        adding = false
        try {
            val customer = projectRepo.addCustomer(name, email)
            file(customer.id, customer.name)
        } catch (e: Exception) {
            error = "Could not add $name: ${e.message}"
        }
    }
}
