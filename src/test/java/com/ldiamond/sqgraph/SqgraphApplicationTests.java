/**
 *    Copyright (C) 2023-present Larry Diamond, All Rights Reserved.
 *
 *    This program is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    license linked below for more details.
 *
 *    For license terms, see <https://github.com/larrydiamond/sqgraph/blob/main/LICENSE.md>.
 **/
package com.ldiamond.sqgraph;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.google.common.collect.HashBasedTable;

@ExtendWith(MockitoExtension.class)     
class SqgraphApplicationTests {

	@TempDir
	File tempDir;

	private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

	/** RestClient whose HTTP calls are answered by the paired MockRestServiceServer */
	private record MockSonar(RestClient restClient, MockRestServiceServer server) {}

	private static MockSonar mockSonar() {
		final RestClient.Builder builder = RestClient.builder();
		final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
		return new MockSonar(builder.build(), server);
	}

	private static String toJson(Object value) {
		try {
			return JSON_MAPPER.writeValueAsString(value);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException(e);
		}
	}

	@Test
	void testAddMeasuresToHistory_nullMeasuresOnResult() {
		final AssembledSearchHistory ash = new AssembledSearchHistory();
		final SearchHistory result = new SearchHistory();
		result.setMeasures(null);
		SqgraphApplication.addMeasuresToHistory(ash, result);
		assertNull(ash.getMeasures());
	}

	@Test
	void testAddMeasuresToHistory_existingMeasuresOnAssembled() {
		final AssembledSearchHistory ash = new AssembledSearchHistory();
		final List<Measures> existing = new ArrayList<>();
		final Measures m0 = new Measures();
		m0.setMetric("existing");
		existing.add(m0);
		ash.setMeasures(existing);
		final SearchHistory result = new SearchHistory();
		final Measures m1 = new Measures();
		m1.setMetric("new");
		result.setMeasures(new Measures[] {m1});
		SqgraphApplication.addMeasuresToHistory(ash, result);
		assertEquals(2, ash.getMeasures().size());
		assertEquals("existing", ash.getMeasures().getFirst().getMetric());
		assertEquals("new", ash.getMeasures().get(1).getMetric());
	}

	@Test
	void testGetHistory_nullBody() {
		final Config config = new Config();
		config.setUrl("prefix");
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("prefix/api/measures/search_history?from=from&p=1&ps=999&component=key&metrics=metrics"))
				.andRespond(withSuccess());
		final AssembledSearchHistory ash = SqgraphApplication.getHistory(config, "from", "key", "metrics", new HttpHeaders(), sonar.restClient());
		assertNotNull(ash);
		assertNull(ash.getMeasures());
		sonar.server().verify();
	}

	@Test
	void testGetHistory_missingPagingStopsAfterFirstPage() {
		final Config config = new Config();
		config.setUrl("prefix");
		final Measures measures = new Measures();
		measures.setMetric("bugs");
		final SearchHistory sh = new SearchHistory();
		sh.setMeasures(new Measures[] {measures});
		final MockSonar sonar = mockSonar();
		// expected once only, a request for a second page fails the test
		sonar.server().expect(requestTo("prefix/api/measures/search_history?from=from&p=1&ps=999&component=key&metrics=metrics"))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		final AssembledSearchHistory ash = SqgraphApplication.getHistory(config, "from", "key", "metrics", new HttpHeaders(), sonar.restClient());
		assertEquals(1, ash.getMeasures().size());
		sonar.server().verify();
	}

	@Test
	void testExpandApplications_appWithQuery_returnsResultWithNullComponents() {
		final Config config = new Config();
		config.setUrl("http://sonar.example");
		final Application app = new Application();
		app.setQuery("myQuery");
		config.setApplications(new Application[] {app});
		final ApiProjectsSearchResults results = new ApiProjectsSearchResults();
		results.setComponents(null);
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("http://sonar.example/api/projects/search?qualifiers=TRK&q=myQuery"))
				.andRespond(withSuccess(toJson(results), MediaType.APPLICATION_JSON));
		new SqgraphApplication().expandApplications(config, new HttpHeaders(), sonar.restClient());
		assertEquals(0, config.getExpandedApplications().size());
		sonar.server().verify();
	}

	@Test
	void testFetchRawMetricsForApps() {
		final Config config = new Config();
		config.setUrl("http://sonar.example");
		config.setMaxReportHistory(30);
		final SQMetrics sqm = new SQMetrics();
		sqm.setMetric("violations");
		config.setMetrics(new SQMetrics[] {sqm});
		final Application app = new Application();
		app.setKey("myApp");
		app.setTitle("My App");
		config.setExpandedApplications(List.of(app));
		final SearchHistory sh = new SearchHistory();
		final Paging paging = new Paging();
		paging.setTotal(0);
		sh.setPaging(paging);
		sh.setMeasures(new Measures[0]);
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo(allOf(
				startsWith("http://sonar.example/api/measures/search_history?from="),
				endsWith("&p=1&ps=999&component=myApp&metrics=violations"))))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		final Map<String, AssembledSearchHistory> result = new SqgraphApplication()
				.fetchRawMetricsForApps(config, SqgraphApplication.populateSynthetics(config), new HttpHeaders(), sonar.restClient());
		assertEquals(1, result.size());
		assertTrue(result.containsKey("myApp"));
		sonar.server().verify();
	}

	@Test
	void testFetchRawMetricsForApps_oneProjectNotFound_othersStillLoad() {
		final Config config = new Config();
		config.setUrl("http://sonar.example");
		config.setMaxReportHistory(30);
		final SQMetrics sqm = new SQMetrics();
		sqm.setMetric("violations");
		config.setMetrics(new SQMetrics[] {sqm});
		final Application missingApp = new Application();
		missingApp.setKey("missingApp");
		missingApp.setTitle("Missing App");
		final Application okApp = new Application();
		okApp.setKey("okApp");
		okApp.setTitle("Ok App");
		config.setExpandedApplications(List.of(missingApp, okApp));
		final SearchHistory sh = new SearchHistory();
		final Paging paging = new Paging();
		paging.setTotal(0);
		sh.setPaging(paging);
		sh.setMeasures(new Measures[0]);
		final MockSonar sonar = mockSonar();
		sonar.server().expect(request -> assertTrue(request.getURI().toString().contains("component=missingApp")))
				.andRespond(withResourceNotFound());
		sonar.server().expect(request -> assertTrue(request.getURI().toString().contains("component=okApp")))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		final Map<String, AssembledSearchHistory> result = new SqgraphApplication()
				.fetchRawMetricsForApps(config, SqgraphApplication.populateSynthetics(config), new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertEquals(1, result.size());
		assertTrue(result.containsKey("okApp"));
		assertFalse(result.containsKey("missingApp"));
	}

	@Test
	void testCreatePdfIfNeeded_noPdf() {
		final Config config = new Config();
		config.setPdf(null);
		config.setMetrics(new SQMetrics[0]);
		// should complete without error and not attempt to write any file
		assertFalse (new SqgraphApplication().createPdfIfNeeded(config, HashBasedTable.create()));
	}

	@Test
	void testCreatePdfIfNeeded_withPdf() {
		final File pdfFile = new File(tempDir, "output.pdf");
		final Config config = new Config();
		config.setPdf(pdfFile.getAbsolutePath());
		config.setMetrics(new SQMetrics[0]);
		config.setApplications(new Application[0]);
		config.setExpandedApplications(new ArrayList<>());
		new SqgraphApplication().createPdfIfNeeded(config, HashBasedTable.create());
		assertTrue(pdfFile.exists());
		assertTrue(pdfFile.length() > 0);
	}

	@Test
	void testGetMetricsListNeeded() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [15];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("beta");
		metricsArray [2] = new SQMetrics();
		metricsArray[2].setMetric("beta");
		metricsArray [3] = new SQMetrics();
		metricsArray[3].setMetric("lines");
		metricsArray [4] = new SQMetrics();
		metricsArray[4].setMetric("UnitTest");
		metricsArray [5] = new SQMetrics();
		metricsArray[5].setMetric("beta");
		metricsArray [6] = new SQMetrics();
		metricsArray[6].setMetric("beta");
		metricsArray [7] = new SQMetrics();
		metricsArray[7].setMetric("beta");
		metricsArray [8] = new SQMetrics();
		metricsArray[8].setMetric("beta");
		metricsArray [9] = new SQMetrics();
		metricsArray[9].setMetric("beta");
		metricsArray [10] = new SQMetrics();
		metricsArray[10].setMetric("UnitTest");
		metricsArray [11] = new SQMetrics();
		metricsArray[11].setMetric("UnitTest");
		metricsArray [12] = new SQMetrics();
		metricsArray[12].setMetric("UnitTest");
		metricsArray [13] = new SQMetrics();
		metricsArray[13].setMetric("UnitTest");
		metricsArray [14] = new SQMetrics();
		metricsArray[14].setMetric("gamma");

		final Map<String, SyntheticMetric> syntheticMetrics = new HashMap<>();
		final SyntheticMetric unitTestSynthetic = new SyntheticMetric() {
			@Override public String getSyntheticName() {
				return "UnitTest";
			}

			@Override public List<String> getRealMetrics() {
				return new ArrayList<>(List.of(
						"violations",
						"lines"));
			}

			@Override public double calculate(Map<String, Double> metrics) {
				double lines = 0;
				Double lineInput = metrics.get("lines");
				if (lineInput != null) lines = lineInput;
				double violations = 0;
				Double violationsInput = metrics.get("violations");
				if (violationsInput != null) violations = violationsInput;
				if ((lines == 0) || (violations == 0)) return 0.0;
				return violations / lines;
			}
		};

		syntheticMetrics.put(unitTestSynthetic.getSyntheticName(), unitTestSynthetic);

		final Set<String> results = SqgraphApplication.getMetricsListNeeded(config, syntheticMetrics);
		assertEquals (5, results.size(), results.toString());
	}

	@Test
	void testPopulatingSynthetics() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		assertEquals(4, synths.size());
	}

	@Test
	void testViolationsPerKLines() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		final SyntheticMetric sm = synths.get("ViolationsPerKLines");
		final Map<String, Double> metrics = new HashMap<>();
		metrics.put("nothingofuse", 999.9);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put("ncloc", 0.0);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put ("ncloc", 500.0);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put ("violations", 500.0);
		assertEquals(1000.0, sm.calculate(metrics));
	}

	@Test
	void testCognitiveComplexityPerKLines() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		final SyntheticMetric sm = synths.get("CognitiveComplexityPerKLines");
		final Map<String, Double> metrics = new HashMap<>();
		metrics.put("nothingofuse", 999.9);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put("ncloc", 0.0);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put ("ncloc", 500.0);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put ("cognitive_complexity", 500.0);
		assertEquals(1000.0, sm.calculate(metrics));
	}

	@Test
	void testBugsPlusSecurity() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("BugsPlusSecurity");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		final SyntheticMetric sm = synths.get("BugsPlusSecurity");
		final Map<String, Double> metrics = new HashMap<>();
		metrics.put("nothingofuse", 999.9);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put("bugs", 2.0);
		assertEquals(2.0, sm.calculate(metrics));

		metrics.put ("vulnerabilities", 5.0);
		assertEquals(7.0, sm.calculate(metrics));

		metrics.put ("security_hotspots", 8.0);
		assertEquals(15.0, sm.calculate(metrics));

		assertEquals(3, SqgraphApplication.getMetricsListNeeded(config, synths).size());
	}

	@Test
	void testBugsPlusSecurityPerKLines() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("BugsPlusSecurityPerKLines");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		final SyntheticMetric sm = synths.get("BugsPlusSecurityPerKLines");
		final Map<String, Double> metrics = new HashMap<>();
		metrics.put("nothingofuse", 999.9);
		assertTrue(Double.isNaN(sm.calculate(metrics)));

		metrics.put("ncloc", 10.0);
		assertEquals(0.0, sm.calculate(metrics));

		metrics.put("bugs", 2.0);
		assertEquals(200.0, sm.calculate(metrics));

		metrics.put ("vulnerabilities", 5.0);
		assertEquals(700.0, sm.calculate(metrics));

		metrics.put ("security_hotspots", 8.0);
		assertEquals(1500.0, sm.calculate(metrics));

		assertEquals(4, SqgraphApplication.getMetricsListNeeded(config, synths).size());
	}

	@Test
	void populateMetricsNoSynthetics() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [1];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		assertEquals(4, synths.size());
		assertNotNull(synths.get("ViolationsPerKLines"));
		assertNotNull(synths.get("CognitiveComplexityPerKLines"));
		assertNotNull(synths.get("BugsPlusSecurity"));
	}

	@Test
	void populateMetricsHasSyntheticPer() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [2];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("something__PER__otherthing");

		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"something", 50.0,
				"otherthing", 25.0));

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		assertEquals(5, synths.size());
		assertNotNull(synths.get("ViolationsPerKLines"));
		assertNotNull(synths.get("CognitiveComplexityPerKLines"));
		assertNotNull(synths.get("BugsPlusSecurity"));
		assertNotNull(synths.get("something__PER__otherthing"));
		assertEquals("something", synths.get("something__PER__otherthing").getRealMetrics().getFirst());
		assertEquals("otherthing", synths.get("something__PER__otherthing").getRealMetrics().get(1));
		assertEquals(2.0, synths.get("something__PER__otherthing").calculate(metrics), 0);
	}

	@Test
	void populateMetricsHasSyntheticPerK() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [2];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("something__PER_K_otherthing");

		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"something", 50.0,
				"otherthing", 25.0));

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		assertEquals(5, synths.size());
		assertNotNull(synths.get("ViolationsPerKLines"));
		assertNotNull(synths.get("CognitiveComplexityPerKLines"));
		assertNotNull(synths.get("BugsPlusSecurity"));
		assertNotNull(synths.get("something__PER_K_otherthing"));
		assertEquals("something", synths.get("something__PER_K_otherthing").getRealMetrics().getFirst());
		assertEquals("otherthing", synths.get("something__PER_K_otherthing").getRealMetrics().get(1));
		assertEquals(2000.0, synths.get("something__PER_K_otherthing").calculate(metrics), 0);
	}

	@Test
	void populateMetricsHasSyntheticPerH() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [2];
		config.setMetrics(metricsArray);
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("something__PER_H_otherthing");

		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"something", 50.0,
				"otherthing", 25.0));

		final Map<String, SyntheticMetric> synths = SqgraphApplication.populateSynthetics(config);
		assertEquals(5, synths.size());
		assertNotNull(synths.get("ViolationsPerKLines"));
		assertNotNull(synths.get("CognitiveComplexityPerKLines"));
		assertNotNull(synths.get("BugsPlusSecurity"));
		assertNotNull(synths.get("something__PER_H_otherthing"));
		assertEquals("something", synths.get("something__PER_H_otherthing").getRealMetrics().getFirst());
		assertEquals("otherthing", synths.get("something__PER_H_otherthing").getRealMetrics().get(1));
		assertEquals(200.0, synths.get("something__PER_H_otherthing").calculate(metrics), 0);
	}

	@Test
	void getHistory() throws ParseException {
		final Config config = new Config();
		config.setUrl("prefix");

		final SearchHistory sh = new SearchHistory();
		final Paging paging = new Paging();
		paging.setTotal(2);
		final Measures[] measuresArray = new Measures[2];
		sh.setMeasures(measuresArray);
		measuresArray [0] = new Measures();
		measuresArray [0].setMetric("first");
		measuresArray [0].setHistory(new History[1]);
		measuresArray [0].history[0] = new History();
		measuresArray [0].history[0].setDate(parseRfc822("Tue, 1 Aug 1995 13:30:00 GMT"));
		measuresArray [0].history[0].setValue(1.0);
		
		measuresArray [1] = new Measures();
		measuresArray [1].setMetric("second");
		measuresArray [1].setHistory(new History[1]);
		measuresArray [1].history[0] = new History();
		measuresArray [1].history[0].setDate(parseRfc822("Wed, 2 Aug 1995 13:30:00 GMT"));
		measuresArray [1].history[0].setValue(2.0);
		
		sh.setPaging(paging);

		final HttpHeaders httpHeaders = SqgraphApplication.buildAuthHeaders("myToken");
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("prefix/api/measures/search_history?from=blah&p=1&ps=999&component=blah&metrics=blah"))
				.andExpect(method(HttpMethod.GET))
				.andExpect(header(HttpHeaders.AUTHORIZATION, "Basic bXlUb2tlbjo="))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		sonar.server().expect(requestTo("prefix/api/measures/search_history?from=blah&p=2&ps=999&component=blah&metrics=blah"))
				.andExpect(method(HttpMethod.GET))
				.andExpect(header(HttpHeaders.AUTHORIZATION, "Basic bXlUb2tlbjo="))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		final AssembledSearchHistory ash = SqgraphApplication.getHistory(config, "blah", "blah", "blah", httpHeaders, sonar.restClient());
		sonar.server().verify();

		assertEquals(4, ash.getMeasures().size());
		assertEquals("first", ash.getMeasures().getFirst().getMetric());
		assertEquals("second", ash.getMeasures().get(1).getMetric());
		assertEquals("first", ash.getMeasures().get(2).getMetric());
		assertEquals("second", ash.getMeasures().get(3).getMetric());
		assertEquals(1, ash.getMeasures().getFirst().history.length);
		assertEquals(1, ash.getMeasures().get(1).history.length);
		assertEquals(1, ash.getMeasures().get(2).history.length);
		assertEquals(1, ash.getMeasures().get(3).history.length);
	}

	@Test
	void getHistoryEmpty() {
	
		final Config config = new Config();
		config.setUrl("prefix");

		final SearchHistory sh = new SearchHistory();
		final Paging paging = new Paging();
		paging.setTotal(0);
		sh.setPaging(paging);
		final Measures[] measuresArray = new Measures[0];
		sh.setMeasures(measuresArray);

		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("prefix/api/measures/search_history?from=blah&p=1&ps=999&component=blah&metrics=blah"))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		final AssembledSearchHistory ash = SqgraphApplication.getHistory(config, "blah", "blah", "blah", new HttpHeaders(), sonar.restClient());
		sonar.server().verify();

		assertEquals(0, ash.getMeasures().size());
	}

    private static Date parseRfc822(String s) throws ParseException {
        return new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.ENGLISH).parse(s);
    }

	@Test 
	void testGetMetricsListNeededEmpty() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [0];
		config.setMetrics(metricsArray);

		final Map<String, SyntheticMetric> syntheticMetrics = new HashMap<>();

		final Set<String> results = SqgraphApplication.getMetricsListNeeded(config, syntheticMetrics);
		assertEquals (0, results.size(), results.toString());
	}

	@Test 
	void testGetMetricsListNeededNoSynthetics() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [2];
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("alpha");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("beta");
		config.setMetrics(metricsArray);

		final Map<String, SyntheticMetric> syntheticMetrics = SqgraphApplication.populateSynthetics(config);

		final Set<String> results = SqgraphApplication.getMetricsListNeeded(config, syntheticMetrics);
		assertEquals (2, results.size(), results.toString());
	}

	@Test 
	void testGetMetricsListNeededWithSynthetics() {
		final Config config = new Config();
		final SQMetrics [] metricsArray = new SQMetrics [2];
		metricsArray [0] = new SQMetrics();
		metricsArray[0].setMetric("ViolationsPerKLines");
		metricsArray [1] = new SQMetrics();
		metricsArray[1].setMetric("CognitiveComplexityPerKLines");
		config.setMetrics(metricsArray);

		final Map<String, SyntheticMetric> syntheticMetrics = SqgraphApplication.populateSynthetics(config);

		final Set<String> results = SqgraphApplication.getMetricsListNeeded(config, syntheticMetrics);
		assertEquals (3, results.size(), results.toString());
	}

	@Test
	void testValidateSonarTokenGood() {
		final Config config = new Config();
		config.setUrl("someurl");
		final ValidationResult validationResult = new ValidationResult();
		validationResult.setValid(true);
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("someurl/api/authentication/validate"))
				.andRespond(withSuccess(toJson(validationResult), MediaType.APPLICATION_JSON));
		final boolean b = new SqgraphApplication().validateSonarToken(config, new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertTrue(b);
	}

	@Test
	void testValidateSonarTokenBad() {
		final Config config = new Config();
		config.setUrl("someurl");
		final ValidationResult validationResult = new ValidationResult();
		validationResult.setValid(false);
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("someurl/api/authentication/validate"))
				.andRespond(withSuccess(toJson(validationResult), MediaType.APPLICATION_JSON));
		final boolean b = new SqgraphApplication().validateSonarToken(config, new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertFalse(b);
	}

	@Test
	void testValidateSonarTokenNull() {
		final Config config = new Config();
		config.setUrl("someurl");
		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("someurl/api/authentication/validate"))
				.andRespond(withSuccess());
		final boolean b = new SqgraphApplication().validateSonarToken(config, new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertFalse(b);
	}

    @Test
    void testViolationsPerKLines_calculation() {
		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"violations", 5.0,
				"ncloc", 2500.0));
		final double value = SqgraphApplication.ViolationsPerKLines.calculate(metrics);
        assertEquals(2.0, value, 0.0001);
    }

    @Test
    void testBugsPlusSecurity_calculation_withMissingValues() {
		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"bugs", 1.0,
				"vulnerabilities", 2.0));
		// security_hotspots absent
		final double value = SqgraphApplication.bugsPlusSecurity.calculate(metrics);
        assertEquals(3.0, value, 0.0001);
    }

    @Test
    void testGetMetricsListNeeded_handlesSyntheticAndRealMetrics() {
		// mock Config and SQMetrics
		final Config cfg = mock(Config.class);
		final SQMetrics sqm1 = mock(SQMetrics.class);
        when(sqm1.getMetric()).thenReturn("metricA");
		final SQMetrics sqm2 = mock(SQMetrics.class);
        when(sqm2.getMetric()).thenReturn("metricSynthetic");

        when(cfg.getMetrics()).thenReturn(new SQMetrics[] { sqm1, sqm2 });

		final SyntheticMetric sm = new SyntheticMetric() {
			@Override public String getSyntheticName() {
				return "metricSynthetic";
			}

			@Override public List<String> getRealMetrics() {
				return Arrays.asList("real1", "real2");
			}

			@Override public double calculate(Map<String, Double> metrics) {
				return 0;
			}
		};

		final Map<String, SyntheticMetric> synthetics = new HashMap<>();
        synthetics.put("metricSynthetic", sm);

		final Set<String> needed = SqgraphApplication.getMetricsListNeeded(cfg, synthetics);
        assertTrue(needed.contains("metricA"));
        assertTrue(needed.contains("real1"));
        assertTrue(needed.contains("real2"));
        // ensure no duplication
        assertEquals(3, needed.size());
    }

    @Test
    void testPopulateSynthetics_createsSynthetic_for_Per_K_and_builtinsPresent() {
		final Config cfg = mock(Config.class);

		final SQMetrics sqmA = mock(SQMetrics.class);
        when(sqmA.getMetric()).thenReturn("a__PER_K_b"); // should create synthetic with multiplier 1000

        when(cfg.getMetrics()).thenReturn(new SQMetrics[] { sqmA });

		final Map<String, SyntheticMetric> synthetics = SqgraphApplication.populateSynthetics(cfg);
        assertNotNull(synthetics);
        // builtin synthetic metrics should be present
        assertTrue(synthetics.containsKey("ViolationsPerKLines"));
        assertTrue(synthetics.containsKey("CognitiveComplexityPerKLines"));
        assertTrue(synthetics.containsKey("BugsPlusSecurity"));
        // our generated synthetic
        assertTrue(synthetics.containsKey("a__PER_K_b"));
		final SyntheticMetric generated = synthetics.get("a__PER_K_b");
		final Map<String, Double> metrics = new HashMap<>(Map.of(
				"a", 2.0,
				"b", 4.0));
		final double v = generated.calculate(metrics); // (1000 * 2) / 4 = 500
        assertEquals(500.0, v, 0.0001);
    }

    @Test
    void testValidateSonarToken_returnsTrueWhenValid() {
		// mocks
		final Config cfg = mock(Config.class);
        when(cfg.getUrl()).thenReturn("http://sonar.example");
		final MockSonar sonar = mockSonar();

		final ValidationResult vr = new ValidationResult();
        vr.setValid(true);

        sonar.server().expect(requestTo("http://sonar.example/api/authentication/validate"))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess(toJson(vr), MediaType.APPLICATION_JSON));

		final SqgraphApplication app = new SqgraphApplication();
		final boolean ok = app.validateSonarToken(cfg, new HttpHeaders(), sonar.restClient());
        assertTrue(ok);
        sonar.server().verify();
    }

	@Test
	void testGetSonarQubeToken_viaSonarLogin() {
		final Map<String, String> env = new HashMap<>();
		env.put("SONARLOGIN", "token-sonarlogin");
		assertEquals("token-sonarlogin", SqgraphApplication.getSonarQubeToken(env::get));
	}

	@Test
	void testGetSonarQubeToken_viaSonarToken() {
		final Map<String, String> env = new HashMap<>();
		env.put("SONAR_TOKEN", "token-sonar-token");
		assertEquals("token-sonar-token", SqgraphApplication.getSonarQubeToken(env::get));
	}

	@Test
	void testGetSonarQubeToken_viaSonarLoginEnv() {
		final Map<String, String> env = new HashMap<>();
		env.put("SONAR_LOGIN", "token-sonar-login");
		assertEquals("token-sonar-login", SqgraphApplication.getSonarQubeToken(env::get));
	}

	@Test
	void testGetSonarQubeToken_viaSonarToken2() {
		final Map<String, String> env = new HashMap<>();
		env.put("SONARTOKEN", "token-sonartoken");
		assertEquals("token-sonartoken", SqgraphApplication.getSonarQubeToken(env::get));
	}

	@Test
	void testGetSonarQubeToken_returnsNullWhenNoneSet() {
		assertNull(SqgraphApplication.getSonarQubeToken(key -> null));
	}

	@Test
	void testExpandApplications_appWithKey() {
		final Config config = new Config();
		final Application app = new Application();
		app.setKey("myKey");
		app.setTitle("My App");
		config.setApplications(new Application[] {app});
		final RestClient localRestClient = mock(RestClient.class);
		new SqgraphApplication().expandApplications(config, new HttpHeaders(), localRestClient);
		assertEquals(1, config.getExpandedApplications().size());
		assertEquals("myKey", config.getExpandedApplications().getFirst().getKey());
		assertEquals("My App", config.getExpandedApplications().getFirst().getTitle());
	}

	@Test
	void testExpandApplications_appWithQuery_returnsComponents() {
		final Config config = new Config();
		config.setUrl("http://sonar.example");
		final Application app = new Application();
		app.setQuery("myQuery");
		config.setApplications(new Application[] {app});

		final ApiProjectsSearchResultsComponents c1 = new ApiProjectsSearchResultsComponents();
		c1.setKey("proj1");
		c1.setName("Project One");
		final ApiProjectsSearchResultsComponents c2 = new ApiProjectsSearchResultsComponents();
		c2.setKey("proj2");
		c2.setName("Project Two");
		final ApiProjectsSearchResults results = new ApiProjectsSearchResults();
		results.setComponents(new ApiProjectsSearchResultsComponents[] {c1, c2});

		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("http://sonar.example/api/projects/search?qualifiers=TRK&q=myQuery"))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess(toJson(results), MediaType.APPLICATION_JSON));

		new SqgraphApplication().expandApplications(config, new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertEquals(2, config.getExpandedApplications().size());
		assertEquals("proj1", config.getExpandedApplications().getFirst().getKey());
		assertEquals("Project One", config.getExpandedApplications().getFirst().getTitle());
		assertEquals("proj2", config.getExpandedApplications().get(1).getKey());
		assertEquals("Project Two", config.getExpandedApplications().get(1).getTitle());
	}

	@Test
	void testExpandApplications_appWithQuery_returnsNull() {
		final Config config = new Config();
		config.setUrl("http://sonar.example");
		final Application app = new Application();
		app.setQuery("myQuery");
		config.setApplications(new Application[] {app});

		final MockSonar sonar = mockSonar();
		sonar.server().expect(requestTo("http://sonar.example/api/projects/search?qualifiers=TRK&q=myQuery"))
				.andRespond(withSuccess());

		new SqgraphApplication().expandApplications(config, new HttpHeaders(), sonar.restClient());
		sonar.server().verify();
		assertEquals(0, config.getExpandedApplications().size());
	}

	@Test
	void testExpandApplications_appWithNoKeyOrQuery() {
		final Config config = new Config();
		final Application app = new Application();
		config.setApplications(new Application[] {app});
		final RestClient localRestClient = mock(RestClient.class);
		new SqgraphApplication().expandApplications(config, new HttpHeaders(), localRestClient);
		assertEquals(0, config.getExpandedApplications().size());
	}

	@Test
	void testBuildTitleLookup() {
		final Config config = new Config();
		final List<Application> apps = new ArrayList<>();
		final Application app1 = new Application();
		app1.setKey("appKey1");
		app1.setTitle("Application One");
		apps.add(app1);
		final Application app2 = new Application();
		app2.setKey("appKey2");
		app2.setTitle("Application Two");
		apps.add(app2);
		config.setExpandedApplications(apps);
		final Map<String, String> titleLookup = SqgraphApplication.buildTitleLookup(config);
		assertEquals(2, titleLookup.size());
		assertEquals("Application One", titleLookup.get("appKey1"));
		assertEquals("Application Two", titleLookup.get("appKey2"));
	}

	@Test
	void testBuildTitleLookup_missingTitleUsesKey() {
		final Application app = new Application();
		app.setKey("appKey1");
		final Config config = new Config();
		config.setExpandedApplications(List.of(app));

		final Map<String, String> titleLookup = SqgraphApplication.buildTitleLookup(config);
		assertEquals("appKey1", titleLookup.get("appKey1"));
	}

	@Test
	void testApplicationGetTitle_returnsTitleWhenPresent() {
		final Application app = new Application();
		app.setKey("appKey1");
		app.setTitle("Application One");
		assertEquals("Application One", app.getTitle());
	}

	@Test
	void testApplicationGetTitle_returnsKeyWhenTitleMissing() {
		final Application app = new Application();
		app.setKey("appKey1");
		assertEquals("appKey1", app.getTitle());
	}

	@Test
	void testApplicationGetTitle_returnsKeyWhenTitleBlank() {
		final Application app = new Application();
		app.setKey("appKey1");
		app.setTitle("  ");
		assertEquals("appKey1", app.getTitle());
	}

	@Test
	void testApplicationGetTitle_returnsNullWhenKeyAndTitleMissing() {
		final Application app = new Application();
		app.setQuery("search");
		assertNull(app.getTitle());
	}

	@Test
	void testLoadDataAndGenerateReport_applicationWithoutTitleUsesKey() {
		final Config config = buildMinimalConfig("http://sonar");
		config.getApplications()[0].setTitle(null);
		final String key = config.getApplications()[0].getKey();
		final Map<String, SyntheticMetric> synthetics = SqgraphApplication.populateSynthetics(config);
		final RestClient rt = mockRestClientForHistory(emptySearchHistory());

		new SqgraphApplication().loadDataAndGenerateReport(config, synthetics, new HttpHeaders(), rt);

		assertEquals(key, config.getExpandedApplications().getFirst().getTitle());
	}

	@Test
	void testBuildAuthHeaders() {
		final HttpHeaders headers = SqgraphApplication.buildAuthHeaders("myToken");
		assertNotNull(headers);
		assertTrue(headers.containsHeader(HttpHeaders.AUTHORIZATION));
		assertEquals("Basic bXlUb2tlbjo=", headers.getFirst(HttpHeaders.AUTHORIZATION));
	}

	private Config buildMinimalConfig(String baseUrl) {
		final Config config = new Config();
		config.setUrl(baseUrl);
		config.setMaxReportHistory(30);
		config.setPdf(null);
		final SQMetrics sqm = new SQMetrics();
		sqm.setMetric("violations");
		config.setMetrics(new SQMetrics[] {sqm});
		final Application app = new Application();
		app.setKey("appKey");
		app.setTitle("App Title");
		config.setApplications(new Application[] {app});
		return config;
	}

	private RestClient mockRestClientForHistory(SearchHistory sh) {
		final MockSonar sonar = mockSonar();
		sonar.server().expect(manyTimes(), request -> assertTrue(request.getURI().getPath().endsWith("/api/measures/search_history")))
				.andRespond(withSuccess(toJson(sh), MediaType.APPLICATION_JSON));
		return sonar.restClient();
	}

	private SearchHistory emptySearchHistory() {
		final SearchHistory sh = new SearchHistory();
		final Paging paging = new Paging();
		paging.setTotal(0);
		sh.setPaging(paging);
		sh.setMeasures(new Measures[0]);
		return sh;
	}

	@Test
	void testLoadDataAndGenerateReport_noPdf() {
		final Config config = buildMinimalConfig("http://sonar.example");
		final Map<String, SyntheticMetric> synthetics = SqgraphApplication.populateSynthetics(config);
		final RestClient rt = mockRestClientForHistory(emptySearchHistory());
		new SqgraphApplication().loadDataAndGenerateReport(config, synthetics, new HttpHeaders(), rt);
		// expanded applications should contain the single app with key
		assertEquals(1, config.getExpandedApplications().size());
		assertEquals("appKey", config.getExpandedApplications().getFirst().getKey());
	}

	@Test
	void testLoadDataAndGenerateReport_withPdf() {
		final File pdfFile = new File(tempDir, "report.pdf");
		final Config config = buildMinimalConfig("http://sonar.example");
		config.setPdf(pdfFile.getAbsolutePath());
		final Map<String, SyntheticMetric> synthetics = SqgraphApplication.populateSynthetics(config);
		final RestClient rt = mockRestClientForHistory(emptySearchHistory());
		new SqgraphApplication().loadDataAndGenerateReport(config, synthetics, new HttpHeaders(), rt);
		assertTrue(pdfFile.exists());
		assertTrue(pdfFile.length() > 0);
	}

	@Test
	void testLoadDataAndGenerateReport_multipleApps() {
		final Config config = buildMinimalConfig("http://sonar.example");
		final Application app2 = new Application();
		app2.setKey("appKey2");
		app2.setTitle("App Two");
		config.setApplications(new Application[] {config.getApplications()[0], app2});
		final Map<String, SyntheticMetric> synthetics = SqgraphApplication.populateSynthetics(config);
		final RestClient rt = mockRestClientForHistory(emptySearchHistory());
		new SqgraphApplication().loadDataAndGenerateReport(config, synthetics, new HttpHeaders(), rt);
		assertEquals(2, config.getExpandedApplications().size());
	}

	/** Local HTTP server standing in for SonarQube, records "path authorization" for every request */
	private HttpServer startFakeSonar(boolean tokenValid, List<String> requests) throws IOException {
		final String historyJson = toJson(emptySearchHistory());
		final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			final String path = exchange.getRequestURI().getPath();
			requests.add(path + " " + exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
			final String body = path.endsWith("/api/authentication/validate") ? "{\"valid\":" + tokenValid + "}" : historyJson;
			final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
			exchange.sendResponseHeaders(200, bytes.length);
			try (OutputStream responseBody = exchange.getResponseBody()) {
				responseBody.write(bytes);
			}
		});
		server.start();
		return server;
	}

	private void runCommandLineRunner(HttpServer server, String token) throws Exception {
		final File configFile = new File(tempDir, "config.json");
		Files.writeString(configFile.toPath(), "{\"url\":\"http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort()
				+ "\",\"maxReportHistory\":30,\"applications\":[{\"key\":\"appKey\",\"title\":\"App Title\"}],\"metrics\":[]}");
		final String previousLogin = SqgraphApplication.login;
		final String previousFilename = SqgraphApplication.filename;
		SqgraphApplication.login = token;
		SqgraphApplication.filename = configFile.getAbsolutePath();
		try {
			new SqgraphApplication().commandLineRunner(null).run();
		} finally {
			SqgraphApplication.login = previousLogin;
			SqgraphApplication.filename = previousFilename;
		}
	}

	@Test
	void testCommandLineRunner_validTokenLoadsHistory() throws Exception {
		final List<String> requests = new CopyOnWriteArrayList<>();
		final HttpServer server = startFakeSonar(true, requests);
		try {
			runCommandLineRunner(server, "goodToken");
		} finally {
			server.stop(0);
		}
		final String authorization = SqgraphApplication.buildAuthHeaders("goodToken").getFirst(HttpHeaders.AUTHORIZATION);
		assertEquals(List.of(
				"/api/authentication/validate " + authorization,
				"/api/measures/search_history " + authorization), requests);
	}

	@Test
	void testCommandLineRunner_invalidTokenStopsBeforeLoadingData() throws Exception {
		final List<String> requests = new CopyOnWriteArrayList<>();
		final HttpServer server = startFakeSonar(false, requests);
		try {
			runCommandLineRunner(server, "badToken");
		} finally {
			server.stop(0);
		}
		final String authorization = SqgraphApplication.buildAuthHeaders("badToken").getFirst(HttpHeaders.AUTHORIZATION);
		assertEquals(List.of("/api/authentication/validate " + authorization), requests);
	}
}
