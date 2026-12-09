// SPDX-License-Identifier: Apache-2.0
//
// Shared SQL normalizer (ADR-0011 C-297, docs/21 section 2): the tokenizer, the normalizer and the
// dialect rules that turn a statement into its literal-free text (10 §9.4, D-22, SEC-35). Java 8
// bytecode and no dependency, like :proto: the agent ships it relocated below
// io.argos.agent.shaded (agent-dist, AgentShading.RELOCATED_PACKAGES) and the server uses it as is,
// so the APM sql_id text and the Database Monitoring query signature come from the same code.

plugins { id("argos.java-agent") }

description = "Argos shared SQL normalizer (agent and server)."
