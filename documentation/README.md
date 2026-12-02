# Documentation

The [Docusaurus](https://docusaurus.io/) site for the Cloud APIM Threat Protection Suite extension.

```bash
npm install
npm start          # dev server on http://localhost:3000/otoroshi-waf-extension/
npm run build      # static build into ./build
npm run serve      # serve the built site
```

From the root of the repository, `mise run doc:dev`, `mise run doc:build` and `mise run doc:serve`
do the same, and `mise run doc:publish` republishes the site without a push.

The build output is **not committed**. Pushing to `main` with changes under `documentation/`
triggers `.github/workflows/documentation.yaml`, which builds the site and publishes it straight to
GitHub Pages as an artifact.
