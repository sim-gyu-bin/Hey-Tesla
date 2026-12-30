package com.heytesla.app.ui

import com.heytesla.app.fleet.FleetUsageMeter
import com.heytesla.app.fleet.FleetUsageSnapshot
import java.util.Locale

private fun usd(amount: Double) = String.format(Locale.US, "\$%.2f", amount)

private fun FleetUsageSnapshot.countsLabel() = "조회 $dataCount · 깨우기 $wakeCount · 명령 $commandCount"

internal fun FleetUsageSnapshot.remainingAmountLabel() = usd(remainingUsd)

internal fun FleetUsageSnapshot.remainingPercentLabel() =
    String.format(Locale.US, "%.1f%%", remainingFraction.toDouble() * 100)

internal fun monthlyBudgetLabel() = String.format(Locale.US, "/ \$%.0f", FleetUsageMeter.MONTHLY_BUDGET_USD)

internal fun FleetUsageSnapshot.usageBreakdownLabel() = "사용 ${usd(estimatedUsd)} · ${countsLabel()}"
