package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.EvalRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatasetTest {

    @TempDir
    Path directory;

    private Path file(String name, String content) throws IOException {
        Path path = directory.resolve(name);
        Files.writeString(path, content);
        return path;
    }

    @Test
    void readsJsonLinesKeepingEachValuesShape() throws IOException {
        Dataset dataset = Dataset.fromJsonLines(file("d.jsonl", """
                {"id": "fr", "inputs": "Capital of France?", "reference_outputs": "Paris"}

                {"id": "rag", "inputs": {"q": "x", "lang": "en"}, "context": ["one", "two"], "tag": "hard"}
                """));

        assertThat(dataset.size()).isEqualTo(2);
        DatasetCase fr = dataset.cases().get(0);
        assertThat(fr.id()).isEqualTo("fr");
        assertThat(fr.inputs()).isEqualTo("Capital of France?");
        assertThat(fr.referenceOutputs()).isEqualTo("Paris");
        assertThat(fr.context()).isNull();

        DatasetCase rag = dataset.cases().get(1);
        assertThat(rag.inputs()).isEqualTo(Map.of("q", "x", "lang", "en"));
        assertThat(rag.context()).isEqualTo(List.of("one", "two"));
        assertThat(rag.metadata()).containsEntry("tag", "hard").doesNotContainKey("id");
    }

    @Test
    void namesTheLineOfARowWithoutAnId() throws IOException {
        Path path = file("d.jsonl", """
                {"id": "a", "inputs": "x"}
                {"inputs": "y"}
                """);

        assertThatThrownBy(() -> Dataset.fromJsonLines(path))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 2")
                .hasMessageContaining("\"id\"");
    }

    @Test
    void namesTheLineThatIsNotJson() throws IOException {
        Path path = file("d.jsonl", "{\"id\": \"a\"}\nnot json\n");

        assertThatThrownBy(() -> Dataset.fromJsonLines(path))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 2");
    }

    @Test
    void rejectsADuplicateId() {
        // A comparison matches by id, so a duplicate would make it ambiguous.
        assertThatThrownBy(() -> Dataset.of(DatasetCase.of("a", "x"), DatasetCase.of("a", "y")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("\"a\" appears more than once");
    }

    @Test
    void readsCsvWithQuotedMultiLineCellsAndEmptyCellsAsAbsent() throws IOException {
        Dataset dataset = Dataset.fromCsv(file("d.csv", """
                id,inputs,reference_outputs,tag
                fr,"Capital of France, please?",Paris,easy
                multi,"line one
                line two",,
                """));

        assertThat(dataset.cases().get(0).inputs()).isEqualTo("Capital of France, please?");
        assertThat(dataset.cases().get(0).metadata()).containsEntry("tag", "easy");
        DatasetCase multi = dataset.cases().get(1);
        assertThat(multi.inputs()).isEqualTo("line one\nline two");
        assertThat(multi.referenceOutputs()).isNull();
    }

    @Test
    void readsACsvContextCellAsOnePassageOrAJsonListOfThem() throws IOException {
        Dataset dataset = Dataset.fromCsv(file("d.csv", """
                id,inputs,context
                one,q,Just one passage.
                many,q,"[""first"",""second""]"
                bracketed,q,[not json] but a passage
                """));

        assertThat(dataset.cases().get(0).context()).isEqualTo("Just one passage.");
        assertThat(dataset.cases().get(1).context()).isEqualTo(List.of("first", "second"));
        assertThat(dataset.cases().get(2).context()).isEqualTo("[not json] but a passage");
    }

    @Test
    void namesTheCsvRowWithoutAnId() throws IOException {
        Path path = file("d.csv", "id,inputs\na,x\n,y\n");

        assertThatThrownBy(() -> Dataset.fromCsv(path))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("row 3");
    }

    @Test
    void aCaseBecomesTheRequestAScorerSees() {
        DatasetCase c = new DatasetCase("rag", "q", "ref", List.of("p1"), Map.of());

        EvalRequest request = c.toRequest("answer");

        assertThat(request.inputs()).isEqualTo("q");
        assertThat(request.outputs()).isEqualTo("answer");
        assertThat(request.referenceOutputs()).isEqualTo("ref");
        assertThat(request.variables()).containsEntry("context", List.of("p1"));
    }

    @Test
    void aCaseWithoutContextSetsNoContextVariable() {
        // The RAG evaluators fail loudly on a missing context; an empty one would score instead.
        assertThat(DatasetCase.of("a", "q").toRequest("x").variables()).doesNotContainKey("context");
    }
}
