<script setup lang="ts">
import DefaultTheme from 'vitepress/theme'
import { useData } from 'vitepress'
import { computed } from 'vue'
import HomeInstallBar from './components/HomeInstallBar.vue'

const { Layout } = DefaultTheme
const { lang } = useData()
const isZh = computed(() => lang.value.startsWith('zh'))
</script>

<template>
  <Layout>
    <template #home-hero-after>
      <HomeInstallBar :lang="isZh ? 'zh' : 'en'" />
    </template>
  </Layout>
</template>
