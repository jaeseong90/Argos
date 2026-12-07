/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.fixture;

import org.springframework.stereotype.Component;

/** Negative fixture of the portability rule: a Spring bean in the portable core (never shipped). */
@Component
public final class SpringInPortable {}
