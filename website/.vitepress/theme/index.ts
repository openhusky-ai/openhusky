import type { Theme } from 'vitepress'
import DefaultTheme from 'vitepress/theme'
import './custom.css'

import Layout from './Layout.vue'
import HomeInstallBar from './components/HomeInstallBar.vue'
import HomeCodeShowcase from './components/HomeCodeShowcase.vue'
import HomeLayers from './components/HomeLayers.vue'
import ArchitectureDiagram from './components/ArchitectureDiagram.vue'
import HomeShowcase from './components/HomeShowcase.vue'
import VersionBadge from './components/VersionBadge.vue'

export default {
  extends: DefaultTheme,
  Layout,
  enhanceApp({ app }) {
    app.component('HomeInstallBar', HomeInstallBar)
    app.component('HomeCodeShowcase', HomeCodeShowcase)
    app.component('HomeLayers', HomeLayers)
    app.component('ArchitectureDiagram', ArchitectureDiagram)
    app.component('HomeShowcase', HomeShowcase)
    app.component('VersionBadge', VersionBadge)
  },
} satisfies Theme
