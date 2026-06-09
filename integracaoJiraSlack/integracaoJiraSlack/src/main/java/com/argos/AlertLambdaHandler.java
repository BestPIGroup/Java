package com.argos;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opencsv.CSVParserBuilder;
import com.opencsv.CSVReaderBuilder;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AlertLambdaHandler implements RequestHandler<S3Event, String> {

    private final S3Client s3Client = S3Client.builder()
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final Pattern NOME_ARQUIVO_PATTERN =
            Pattern.compile("^logAlertas/(\\d{2}-\\d{2}-\\d{2})_([a-fA-F0-9]{2}(?::[a-fA-F0-9]{2}){5})\\.csv$", Pattern.CASE_INSENSITIVE);

    private static class DadosConfiguracao {
        String serverAlias;
        String cidadeUnidade;
        String slackWebhook;
        String jiraUrl;
        String jiraEmail;
        String jiraToken;
        String jiraProjectKey;
    }

    @Override
    public String handleRequest(S3Event s3Event, Context context) {
        try {
            S3EventNotificationRecord record = s3Event.getRecords().getFirst();
            String bucketName = record.getS3().getBucket().getName();
            String s3Key = URLDecoder.decode(record.getS3().getObject().getKey(), StandardCharsets.UTF_8);

            context.getLogger().log("Gatilho S3 interceptado para o objeto: " + s3Key);

            Matcher matcher = NOME_ARQUIVO_PATTERN.matcher(s3Key);
            if (!matcher.matches()) {
                context.getLogger().log("Arquivo ignorado por não corresponder ao padrão 'logAlertas/DD-MM-AA_XX:XX:XX:XX:XX:XX.csv'.");
                return "Arquivo ignorado.";
            }

            String dataStr = matcher.group(1);
            LocalDate dataArquivo;
            try {
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("dd-MM-yy");
                dataArquivo = LocalDate.parse(dataStr, formatter);
            } catch (DateTimeException e) {
                context.getLogger().log("Data inválida no nome do arquivo: " + s3Key);
                return "Arquivo ignorado (data inválida).";
            }

            LocalDate hoje = LocalDate.now(ZoneId.of("America/Sao_Paulo"));
            if (!dataArquivo.equals(hoje)) {
                context.getLogger().log(String.format(
                        "Arquivo ignorado: data %s não corresponde à data atual %s.", dataArquivo, hoje));
                return "Arquivo ignorado (data não é hoje).";
            }

            String mac = matcher.group(2);
            context.getLogger().log("Mac extraído: " + mac + ". Buscando credenciais no MySQL...");

            DadosConfiguracao config = buscarConfiguracaoCompletaPorMac(mac);

            List<String> alertas = processarMetricasS3(bucketName, s3Key);

            if (!alertas.isEmpty()) {
                context.getLogger().log(String.format("Falhas encontradas para o servidor %s. Total: %d", config.serverAlias, alertas.size()));

                StringBuilder descricaoJira = new StringBuilder("Logs de falhas mapeados no hardware:\n");
                for (String alerta : alertas) {
                    descricaoJira.append(alerta).append("\n");
                }

                String jiraKey = criarChamadoJiraDinamico(
                        String.format("Falha de Monitoramento - Servidor %s (%s) - Unidade %s", config.serverAlias, mac, config.cidadeUnidade),
                        descricaoJira.toString(),
                        config
                );
                context.getLogger().log("Chamado Jira registrado sob a chave: " + jiraKey);

                String mensagemSlack = String.format(
                        ":rotating_light: *Alerta Argos - Incidente de Hardware*\n" +
                                "• *Servidor:* `%s` (%s)\n" +
                                "• *Localidade:* Unidade %s\n" +
                                "• *Total de Ocorrências:* %d\n" +
                                "• *Chamado Jira Criado:* <%s/browse/%s|%s>",
                        config.serverAlias, mac, config.cidadeUnidade, alertas.size(), config.jiraUrl, jiraKey, jiraKey
                );

                enviarAlertaSlack(config.slackWebhook, mensagemSlack);
                context.getLogger().log("Fluxo de alertas roteado com sucesso.");
            } else {
                context.getLogger().log("Nenhuma anomalia identificada nas linhas do arquivo.");
            }

            return "Processamento executado com sucesso.";

        } catch (Exception e) {
            context.getLogger().log("ERRO CRITICO NA EXECUCAO DA LAMBDA: " + e.getMessage());
            return "Erro: " + e.getMessage();
        }
    }

    private List<String> processarMetricasS3(String bucket, String key) throws Exception {
        List<String> alertasEncontrados = new ArrayList<>();
        var getObjectRequest = GetObjectRequest.builder().bucket(bucket).key(key).build();
        var parser = new CSVParserBuilder().withSeparator(';').build();

        try (var s3Stream = s3Client.getObject(getObjectRequest);
             var reader = new CSVReaderBuilder(new InputStreamReader(s3Stream, StandardCharsets.UTF_8))
                     .withCSVParser(parser).build()) {

            String[] linha;
            boolean primeiraLinha = true;

            while ((linha = reader.readNext()) != null) {
                if (primeiraLinha) {
                    primeiraLinha = false;
                    continue;
                }
                if (linha.length >= 3 && !linha[0].isEmpty() && !linha[2].isEmpty()) {
                    alertasEncontrados.add(String.format("[%s] - %s", linha[0], linha[2]));
                }
            }
        }
        return alertasEncontrados;
    }

    private String criarChamadoJiraDinamico(String resumo, String descricao, DadosConfiguracao config) throws Exception {
        String urlFinal = config.jiraUrl + "/rest/api/3/issue";
        String authStr = config.jiraEmail + ":" + config.jiraToken;
        String authHeader = "Basic " + Base64.getEncoder().encodeToString(authStr.getBytes(StandardCharsets.UTF_8));

        String resumoFormatado = resumo
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");

        String[] linhas = descricao.split("\n", -1);
        StringBuilder paragrafosJson = new StringBuilder();

        for (int i = 0; i < linhas.length; i++) {
            String linhaEscapada = linhas[i]
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\t", "\\t");

            if (i > 0) {
                paragrafosJson.append(",");
            }
            paragrafosJson.append("""
                { "type": "paragraph", "content": [ { "type": "text", "text": "%s" } ] }
                """.formatted(linhaEscapada));
        }

        String jsonPayload = """
            {
              "fields": {
                "project": { "key": "%s" },
                "summary": "%s",
                "issuetype": { "name": "Task" },
                "description": {
                  "type": "doc", "version": 1,
                  "content": [ %s ]
                }
              }
            }
            """.formatted(config.jiraProjectKey, resumoFormatado, paragrafosJson.toString());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(urlFinal))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 201) {
            JsonNode root = objectMapper.readTree(response.body());
            return root.get("key").asText();
        } else {
            throw new RuntimeException("Falha API Jira. Código Status HTTP: " + response.statusCode() + " Resposta: " + response.body());
        }
    }

    private DadosConfiguracao buscarConfiguracaoCompletaPorMac(String mac) throws Exception {
        String url = "jdbc:mysql://" + System.getenv("DB_HOST") + ":3306/projeto_Argos" +
                "?useTimezone=true&serverTimezone=America/Sao_Paulo&characterEncoding=UTF-8&useUnicode=true";

        String query = """
            SELECT s.alias, u.cidade, sj.webhook_slack, sj.url_jira, sj.email_jira, sj.token_api, sj.key_url_jira
            FROM servidor s
            JOIN unidade u ON s.fk_unidade = u.id_unidade
            JOIN slackJira sj ON u.id_unidade = sj.id_unidade_slackJira
            WHERE s.endereco_mac = ?
            LIMIT 1;
        """;

        try (Connection conn = DriverManager.getConnection(url, System.getenv("DB_USER"), System.getenv("DB_PASSWORD"));
             PreparedStatement stmt = conn.prepareStatement(query)) {

            stmt.setString(1, mac);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    DadosConfiguracao config = new DadosConfiguracao();
                    config.serverAlias = rs.getString("alias");
                    config.cidadeUnidade = rs.getString("cidade");
                    config.slackWebhook = rs.getString("webhook_slack");
                    config.jiraUrl = rs.getString("url_jira");
                    config.jiraEmail = rs.getString("email_jira");
                    config.jiraToken = rs.getString("token_api");
                    config.jiraProjectKey = rs.getString("key_url_jira");
                    return config;
                }
                throw new RuntimeException("Nenhum ambiente ativo correspondente ao MAC localizado na tabela slackJira.");
            }
        }
    }

    private void enviarAlertaSlack(String webhookUrl, String mensagem) throws Exception {
        String textoFormatado = mensagem
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");

        String jsonPayload = "{\"text\": \"" + textoFormatado + "\"}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(webhookUrl))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("Erro ao disparar mensagem para o Webhook do Slack. Código HTTP: " + response.statusCode());
        }
    }
}