# LED Lamp

App Android próprio para controlar a fita LED Bluetooth MR Star (GATT--DEMO) de 66 LEDs, sem PIN nem senha.

- Aba Principal: conexão, ligar/desligar, cores, brilho e os efeitos do simulador
  (super-máquina, cometa, correndo, água correndo, abrir/fechar centro-bordas,
  arco-íris, estrelas, fogo/vela e barra de progresso) chamando o efeito interno
  mais próximo do controlador, com ajustes de cor, rastro, velocidade e vista
  de dentro/fora.
- Aba Agendamento: ligar e desligar automaticamente, cada um com chave
  liga/desliga, hora e dias da semana; ao salvar, o app acerta o relógio
  da fita e envia os dois agendamentos ao controlador.
- Aba Explorador de efeitos: tudo do LED Testes v0.4 — efeitos um por um
  (Anterior/Próximo, ±10, repetir), nomes conhecidos, favoritos salvos,
  velocidade, direção, definir quantidade de LEDs (66) e registro compartilhável.

Observação: o desenho exato pixel a pixel do simulador (super-máquina
sincronizado nas três barrigas 8/11/14 e o letreiro) ainda não foi comprovado
neste controlador; os botões usam os efeitos internos mais próximos.

Compilação pelo GitHub Actions (workflow em .github/workflows/build-apk.yml),
com chave fixa do projeto (keystore.b64) para instalar por cima das versões
anteriores. Pacote: br.com.cadista.ledlamp.
