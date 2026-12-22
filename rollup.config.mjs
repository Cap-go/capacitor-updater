export default [
  {
    input: 'dist/esm/index.js',
    output: [
      {
        file: 'dist/plugin.js',
        format: 'iife',
        name: 'capacitorCapacitorUpdater',
        globals: {
          '@capacitor/core': 'capacitorExports',
        },
        sourcemap: true,
        inlineDynamicImports: true,
      },
      {
        file: 'dist/plugin.cjs.js',
        format: 'cjs',
        sourcemap: true,
        inlineDynamicImports: true,
      },
    ],
    external: ['@capacitor/core'],
  },
  {
    input: 'dist/esm/webview-stats-bootstrap.js',
    output: {
      file: 'dist/webview-stats-bootstrap.js',
      format: 'iife',
      name: 'capgoWebViewStatsBootstrap',
      sourcemap: true,
    },
  },
];
