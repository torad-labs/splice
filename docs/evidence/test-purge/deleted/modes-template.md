# Deleted tests: modes-template (1)

### modes/template/src/test/kotlin/splice/modes/template/TemplateCatalogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the mode loads through the catalog with no finding | **duplicate**: Its catalog-findings check and offeredAs naming are repeated by the tableapp and templateapp catalog tests, and the mode is a template with no logic of its own. | TableAppModeTest.kt > manifest loads cleanly through ModeCatalog and is off by default; TemplateAppCatalogTest.kt > the mode loads through the catalog with no finding, as an mcp mode |
