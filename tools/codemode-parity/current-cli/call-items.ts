import type { CallMembers, ObjectValue } from "./types";

// Members in the order Codex 0.179 declares and sends them, so that a returned item can be compared as a whole.
/** One exec call as the model sends it. */
export const execItem = (callId: string, input: string, id: string | undefined, members?: CallMembers): ObjectValue => ({
  type: "custom_tool_call", ...(id ? { id } : {}), ...(members ? { status: members.status } : {}), call_id: callId, name: "exec",
  ...(members ? { namespace: members.namespace } : {}), input,
});
/** One wait call as the model sends it. The wire has its arguments as text; the gateway fixture resolves the cell first. */
export const waitItem = (callId: string, args: string | ObjectValue, id: string | undefined, members?: CallMembers): ObjectValue => ({
  type: "function_call", ...(members ? { status: members.status } : {}), ...(id ? { id } : {}), name: "wait",
  ...(members ? { namespace: members.namespace } : {}), arguments: args, call_id: callId,
});
