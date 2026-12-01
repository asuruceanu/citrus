/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


package org.citrusframework.distribution.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A piece of a test's output in print order: text from standard output ({@value #OUT}) or standard error
 * ({@value #ERR}), or a gap ({@value #GAP}) of {@code droppedBytes} that were not kept.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutputChunk(String stream, String text, Long droppedBytes) {

    public static final String OUT = "OUT";
    public static final String ERR = "ERR";
    public static final String GAP = "GAP";

    public static OutputChunk out(String text) {
        return new OutputChunk(OUT, text, null);
    }

    public static OutputChunk err(String text) {
        return new OutputChunk(ERR, text, null);
    }

    public static OutputChunk gap(long droppedBytes) {
        return new OutputChunk(GAP, null, droppedBytes);
    }

    @JsonIgnore
    public boolean isGap() {
        return GAP.equals(stream);
    }
}
