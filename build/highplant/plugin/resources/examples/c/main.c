#include <stdio.h>

int add(int left, int right) {
  return left + right;
}

int main(void) {
  int answer = add(20, 22);
  printf("Hello from highplant! %d\n", answer);
  return answer == 42 ? 0 : 1;
}
