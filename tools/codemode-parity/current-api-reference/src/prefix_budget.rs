use codex_protocol::openai_models::ModelMessages;
use codex_protocol::openai_models::IndirectDescriptionPrefixes;
const DEFAULT_DESCRIPTION_PREFIX_BUDGET_BYTES: usize = 512;
pub struct ResolvedModelMessages<'a> { pub catalog_messages: Option<&'a ModelMessages> }
impl ResolvedModelMessages<'_> {
    pub fn validate_description_prefix_budget(&self) -> Result<(), String> {
        let Some(tools) = self
            .catalog_messages
            .and_then(|messages| messages.tools.as_ref())
        else {
            return Ok(());
        };
        let indirect = tools.indirect_description_prefixes.as_ref();
        let bytes: usize = [
            tools
                .functions_namespace_functions_description_prefixes
                .as_ref(),
            indirect.and_then(|prefixes| prefixes.namespaces.as_ref()),
            indirect.and_then(|prefixes| prefixes.builtin_tool_namespaces.as_ref()),
            indirect.and_then(|prefixes| prefixes.mcp_servers.as_ref()),
        ]
        .into_iter()
        .flatten()
        .flat_map(|map| map.values())
        .map(|prefix| prefix.trim().len())
        .sum();
        let limit = tools
            .description_prefix_budget_bytes
            .unwrap_or(DEFAULT_DESCRIPTION_PREFIX_BUDGET_BYTES);
        if bytes > limit {
            return Err(format!(
                "Model catalog tool description prefixes total {bytes} UTF-8 bytes, exceeding description_prefix_budget_bytes ({limit})"
            ));
        }
        Ok(())
    }
}
