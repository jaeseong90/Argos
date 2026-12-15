// SPDX-License-Identifier: Apache-2.0
//
// A value once it has stayed the same for a while: the install generator and the profile preview
// ask the server only after typing pauses.
import { useEffect, useState } from 'react';

/** `value`, once it has stayed the same for `ms`. */
export function useSettled<T>(value: T, ms: number): T {
  const [settled, setSettled] = useState(value);
  useEffect(() => {
    const timer = setTimeout(() => {
      setSettled(value);
    }, ms);
    return () => {
      clearTimeout(timer);
    };
  }, [value, ms]);
  return settled;
}
