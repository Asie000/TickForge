import { createRouter, createWebHistory } from 'vue-router'
import TerminalView from '@/views/TerminalView.vue'
import WatchlistView from '@/views/WatchlistView.vue'
import BacktestView from '@/views/BacktestView.vue'
import JournalView from '@/views/JournalView.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'terminal', component: TerminalView },
    { path: '/watchlist', name: 'watchlist', component: WatchlistView },
    { path: '/backtest', name: 'backtest', component: BacktestView },
    { path: '/journal', name: 'journal', component: JournalView },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

export default router
