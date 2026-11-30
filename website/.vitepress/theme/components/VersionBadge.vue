<script setup lang="ts">
defineProps<{
  label?: string
}>()
</script>

<template>
  <span class="oh-ver-badge">{{ label || 'v0.3.0' }}</span>
</template>
