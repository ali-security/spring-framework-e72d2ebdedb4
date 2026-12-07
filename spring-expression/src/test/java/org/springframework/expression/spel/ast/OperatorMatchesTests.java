/*
 * Copyright 2002-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.expression.spel.ast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import org.springframework.expression.spel.ExpressionState;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelMessage;
import org.springframework.expression.spel.standard.SpelExpression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Unit tests for SpEL's {@code matches} operator, with an emphasis on the
 * bounded pattern cache.
 *
 * @see OperatorMatches
 */
class OperatorMatchesTests {

	private final SpelExpressionParser parser = new SpelExpressionParser();


	@Test
	void patternCacheSizeIsBounded() {
		assertThat(OperatorMatches.MAX_PATTERN_CACHE_SIZE).isEqualTo(256);
	}

	@Test
	void patternCacheDoesNotGrowBeyondTheMaximumCacheSize() throws Exception {
		SpelExpression expression = parseMatchesExpression();
		StandardEvaluationContext context = new StandardEvaluationContext();
		context.setVariable("input", "abc");

		// Feed the operator far more distinct regular expressions than the cache
		// is allowed to hold: prior to the fix, every one of them was retained in
		// an unbounded ConcurrentHashMap.
		int distinctRegexCount = OperatorMatches.MAX_PATTERN_CACHE_SIZE * 4;
		for (int i = 0; i < distinctRegexCount; i++) {
			context.setVariable("regex", distinctRegex(i));
			assertThat(expression.getValue(context, Boolean.class)).isTrue();
		}

		PatternCacheAccessor patternCache = patternCache(expression);
		assertThat(patternCache.size()).isLessThanOrEqualTo(OperatorMatches.MAX_PATTERN_CACHE_SIZE);
		assertThat(patternCache.sizeLimit()).isEqualTo(OperatorMatches.MAX_PATTERN_CACHE_SIZE);

		// Evicted patterns are transparently recompiled, so results stay correct.
		context.setVariable("regex", distinctRegex(0));
		assertThat(expression.getValue(context, Boolean.class)).isTrue();
		context.setVariable("regex", "does-not-match");
		assertThat(expression.getValue(context, Boolean.class)).isFalse();
		assertThat(patternCache.size()).isLessThanOrEqualTo(OperatorMatches.MAX_PATTERN_CACHE_SIZE);
	}

	@Test
	void invalidRegexIsRejectedAndNeverCached() throws Exception {
		SpelExpression expression = parseMatchesExpression();
		StandardEvaluationContext context = new StandardEvaluationContext();
		context.setVariable("input", "abc");
		context.setVariable("regex", "abc(");

		for (int i = 0; i < 2; i++) {
			assertThatExceptionOfType(SpelEvaluationException.class)
					.isThrownBy(() -> expression.getValue(context, Boolean.class))
					.satisfies(ex -> assertThat(ex.getMessageCode()).isEqualTo(SpelMessage.INVALID_PATTERN));
		}
		assertThat(patternCache(expression).size()).isZero();
	}

	@Test
	void overlyLongRegexIsRejectedBeforeCompilationAndNeverCached() throws Exception {
		SpelExpression expression = parseMatchesExpression();
		StandardEvaluationContext context = new StandardEvaluationContext();
		context.setVariable("input", "abc");

		StringBuilder regex = new StringBuilder("abc|");
		while (regex.length() < 1000) {
			regex.append('x');
		}
		context.setVariable("regex", regex.toString());
		assertThat(expression.getValue(context, Boolean.class)).isTrue();
		assertThat(patternCache(expression).size()).isEqualTo(1);

		// 1001 characters and syntactically invalid: the length threshold must be
		// enforced before any attempt to compile (or cache) the regular expression.
		regex.append('(');
		assertThat(regex).hasSize(1001);
		context.setVariable("regex", regex.toString());
		for (int i = 0; i < 2; i++) {
			assertThatExceptionOfType(SpelEvaluationException.class)
					.isThrownBy(() -> expression.getValue(context, Boolean.class))
					.satisfies(ex -> assertThat(ex.getMessageCode()).isEqualTo(SpelMessage.MAX_REGEX_LENGTH_EXCEEDED));
		}
		assertThat(patternCache(expression).size()).isEqualTo(1);
	}

	@Test
	void matchesEvaluatesPositivelyAndNegatively() {
		StandardEvaluationContext context = new StandardEvaluationContext();
		assertThat(parser.parseExpression("'5.00' matches '^-?\\d+(\\.\\d{2})?$'")
				.getValue(context, Boolean.class)).isTrue();
		assertThat(parser.parseExpression("'5.0067' matches '^-?\\d+(\\.\\d{2})?$'")
				.getValue(context, Boolean.class)).isFalse();
	}

	@Test
	void constructorUsesBoundedPatternCache() throws Exception {
		OperatorMatches operator = new OperatorMatches(0, 28,
				stringLiteral("'5.0067'"), stringLiteral("'^-?\\d+(\\.\\d{2})?$'"));

		ExpressionState state = new ExpressionState(new StandardEvaluationContext());
		assertThat(operator.getValueInternal(state).getValue()).isEqualTo(Boolean.FALSE);
		assertThat(patternCache(operator).sizeLimit()).isEqualTo(OperatorMatches.MAX_PATTERN_CACHE_SIZE);
		assertThat(patternCache(operator).size()).isEqualTo(1);
	}


	private SpelExpression parseMatchesExpression() {
		return (SpelExpression) this.parser.parseExpression("#input matches #regex");
	}

	private static String distinctRegex(int index) {
		// Always matches "abc", but the regex text itself is unique per index.
		return "abc|no-match-" + index;
	}

	private static StringLiteral stringLiteral(String quotedValue) {
		return new StringLiteral(quotedValue, 0, quotedValue.length(), quotedValue);
	}

	private static PatternCacheAccessor patternCache(SpelExpression expression) throws Exception {
		return patternCache((OperatorMatches) expression.getAST());
	}

	private static PatternCacheAccessor patternCache(OperatorMatches operator) throws Exception {
		Field field = OperatorMatches.class.getDeclaredField("patternCache");
		field.setAccessible(true);
		return new PatternCacheAccessor(field.get(operator));
	}


	/**
	 * Reflective view onto the private pattern cache held by an {@link OperatorMatches}.
	 */
	private static class PatternCacheAccessor {

		private final Object patternCache;

		PatternCacheAccessor(Object patternCache) {
			assertThat(patternCache).isNotNull();
			this.patternCache = patternCache;
		}

		int size() throws Exception {
			return invoke("size");
		}

		int sizeLimit() throws Exception {
			return invoke("sizeLimit");
		}

		private int invoke(String methodName) throws Exception {
			Method method = this.patternCache.getClass().getDeclaredMethod(methodName);
			method.setAccessible(true);
			return (Integer) method.invoke(this.patternCache);
		}
	}

}
