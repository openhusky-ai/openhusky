<script setup lang="ts">
defineProps<{
  label?: string
}>()
</script>

<template>
  <span class="oh-ver-badge">{{ label || 'v0.2 / main' }}</span>
</template>
