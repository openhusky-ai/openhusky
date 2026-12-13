package dev.openhusky.core.runtime;

sealed interface Route permits Phase, Exit {}
