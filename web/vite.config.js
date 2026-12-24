import { defineConfig } from 'vite'

export default defineConfig({
  define: {
    __VUE_OPTIONS_API__: true,
    __VUE_PROD_DEVTOOLS__: false,
    __VUE_PROD_HYDRATION_MISMATCH_DETAILS__: false,
  },
  resolve: { alias: { vue: 'vue/dist/vue.esm-bundler.js' } },
  server: {
    host: '127.0.0.1',
    proxy: { '/api': process.env.ZHIPING_DIRECT === '1' ? 'http://127.0.0.1:8080' : 'http://127.0.0.1:8090' },
  },
})
