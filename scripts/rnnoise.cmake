# RNNoise 0.1 tries to trap invalid model activations with a null store.
# Clang can remove that store. Keep the trap in the build copy.
file(READ "${RN}/src/rnn.c" source)
string(REPLACE "*(int*)0=0;" "abort();" source "${source}")
file(CONFIGURE OUTPUT "${RNN_C}" CONTENT "#include <stdlib.h>\n${source}" @ONLY)
