TelaLocal - app Android para espelhar a tela do celular na rede local

Como usar
1. Abra o projeto no Android Studio.
2. Conecte o Samsung por USB e ative a Depuração USB.
3. Clique em Run para instalar.
4. No app, toque em "Iniciar compartilhamento" e permita a captura de tela.
5. Conecte outro celular na mesma rede Wi-Fi e abra o link mostrado (ex.: http://192.168.x.x:8080).

Observações
- Funciona apenas na mesma rede local.
- O app não grava vídeo/frames no armazenamento: mantém apenas o último frame na memória para transmitir.
- Para reduzir uso de CPU/memória, ajuste o delay/JPEG no ScreenCaptureService.kt.
- Algumas redes Wi-Fi bloqueiam acesso entre aparelhos (isolamento de clientes). Nesse caso, teste em outra rede.
